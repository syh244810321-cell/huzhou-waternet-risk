"""Local-only frozen CatBoost inference and explanation. No cloud calls or background polling."""
from __future__ import annotations
import hashlib, hmac, json, math, os, re, sys, threading, traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import numpy as np
import pandas as pd
from catboost import Pool
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT))
from tools import pipe_burst_forecast_v2 as frozen
MODEL_DIR=ROOT/'models/annual-v2'
FEATURE_LABELS={'GJ':'管径','PIPEAGE':'管龄','BURDEP':'埋深','GWLEV':'地下水位','CZ':'管材','INSTYPE':'敷设方式','JOINTT':'接口','GEO':'地质','RDTYPE':'道路类型','TRAF':'交通负荷','BLDENS':'建筑密度','FAC':'周边设施','LMX':'路面类型','QDMS':'起点埋深','ZDMS':'终点埋深','ISSUB':'是否支管'}

class FrozenEngine:
 def __init__(self):
  self.manifest=json.loads((MODEL_DIR/'model-manifest.json').read_text(encoding='utf-8'))
  self.bundle=frozen.load_model(MODEL_DIR/'burst-model-2024-v2.joblib')
  self.lock=threading.Lock()
 def calibration(self):
  path=MODEL_DIR/'calibration.json'
  if not path.exists():return None
  c=json.loads(path.read_text(encoding='utf-8'))
  return c if c.get('enabled') and c.get('modelSha256')==self.manifest['modelSha256'] else None
 @staticmethod
 def frame(rows,year):
  if not isinstance(rows,list) or not 1<=len(rows)<=20000:raise ValueError('需提供 1 至 20000 条管段')
  if not isinstance(year,int) or not 2024<=year<=2100:raise ValueError('目标年需在 2024 至 2100 之间')
  out=[];ids=set()
  for row in rows:
   no=str(row.get('pipeNo') or '').strip()
   if not no or no in ids:raise ValueError('管段编号为空或重复')
   ids.add(no)
   attrs=row.get('attributes') or {};canon={}
   for k,v in attrs.items():
    m=re.search(r'\(([A-Z][A-Z0-9]*)\)\s*$',str(k));canon[m.group(1) if m else str(k)]=v
   missing=[k for k in frozen.FEATURES if k not in canon]
   if missing:raise ValueError('管段 '+no+' 缺少模型字段：'+', '.join(missing)+'；请补齐或明确记录为未知')
   rec={k:canon.get(k) for k in frozen.FEATURES}
   install=row.get('installYear') or canon.get('JSNF')
   try:
    if install and str(install).strip() not in ('0','0.0'):
     rec['PIPEAGE']=year-int(float(str(install)[:4]))
    elif rec.get('PIPEAGE') is not None:rec['PIPEAGE']=float(rec['PIPEAGE'])+year-2024
   except (ValueError,TypeError):pass
   rec['ID']=str(row.get('pipeId') or no);rec['BH']=no;out.append(rec)
  frame=pd.DataFrame(out)
  for k in frozen.STATIC_NUMERIC:frame[k]=pd.to_numeric(frame[k],errors='coerce')
  for k in frozen.STATIC_CATEGORICAL:frame[k]=frame[k].astype('string').fillna('未知').astype(str)
  if frame['PIPEAGE'].lt(0).any():raise ValueError('目标年早于管段建设年份')
  return frame
 def predict(self,payload):
  frame=self.frame(payload.get('rows'),payload.get('year'));cal=self.calibration()
  with self.lock:rank=frozen.rank_scores(self.bundle,frame)
  probs=None
  if cal:
   z=np.clip(cal['coefficient']*rank+cal['intercept'],-40,40);probs=1/(1+np.exp(-z))
  return {'modelVersion':self.manifest['modelVersion'],'modelSha256':self.manifest['modelSha256'],'trainingYear':2024,'targetYear':payload['year'],'serviceSha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),'calibrationSha256':hashlib.sha256((MODEL_DIR/'calibration.json').read_bytes()).hexdigest() if cal else None,'scoreKind':'rank_score','probabilityCalibrated':bool(cal),'calibrationVersion':cal.get('version') if cal else None,'inputAssumption':'2024 样例静态属性按目标年折算管龄；未知的实际年度变更未推断','validationScope':'2024 同源构造样例内部验证，非独立年度现场效果','items':[{'pipeNo':str(frame.iloc[i]['BH']),'rankScore':float(rank[i]),'calibratedProbability':float(probs[i]) if probs is not None else None} for i in range(len(frame))]}
 def explain(self,payload):
  rows=payload.get('rows') or []
  if len(rows)>50:raise ValueError('单次最多解释 50 条管段')
  frame=self.frame(rows,payload.get('year'));items=[]
  with self.lock:
   for name,model,cols,cats in [('A',self.bundle['base_model'],frozen.BASE_FEATURES,frozen.BASE_CATEGORICAL),('B',self.bundle['static_model'],frozen.STATIC_FEATURES,frozen.STATIC_CATEGORICAL)]:
    pool=Pool(frame[cols],cat_features=cats);sv=model.get_feature_importance(pool,type='ShapValues');margins=np.asarray(model.predict(pool,prediction_type='RawFormulaVal'))
    if not np.allclose(sv.sum(axis=1),margins,atol=1e-6):raise RuntimeError('SHAP 加和校验失败')
    for i in range(len(frame)):
     order=np.argsort(np.abs(sv[i,:-1]))[::-1][:5]
     items.append({'pipeNo':str(frame.iloc[i]['BH']),'model':name,'expectedLogOdds':float(sv[i,-1]),'rawLogOdds':float(margins[i]),'otherContributionLogOdds':float(sv[i,:-1].sum()-sv[i,order].sum()),'shownTopFactors':len(order),'additivityError':float(abs(sv[i].sum()-margins[i])),'factors':[{'key':cols[j],'label':FEATURE_LABELS.get(cols[j],cols[j]),'value':None if pd.isna(frame.iloc[i][cols[j]]) else str(frame.iloc[i][cols[j]]),'contributionLogOdds':float(sv[i,j]),'direction':'推高模型输出' if sv[i,j]>0 else '压低模型输出'} for j in order]})
  return {'modelVersion':self.manifest['modelVersion'],'trainingYear':2024,'year':payload['year'],'explanations':items,'caveat':'A/B 各自的对数几率贡献；不是融合排序分的可加解释，也不是因果结论。'}

def serve():
 token=os.environ.get('WATER_PRODUCT_MODEL_TOKEN','')
 if not token:raise SystemExit('WATER_PRODUCT_MODEL_TOKEN is required')
 engine=FrozenEngine()
 class Handler(BaseHTTPRequestHandler):
  def reply(self,status,data):
   body=json.dumps(data,ensure_ascii=False,allow_nan=False).encode();self.send_response(status);self.send_header('Content-Type','application/json; charset=utf-8');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
  def do_GET(self):
   if self.path=='/health':return self.reply(200,{'status':'ok','modelVersion':engine.manifest['modelVersion'],'calibrationReady':bool(engine.calibration())})
   self.reply(404,{'error':'not found'})
  def do_POST(self):
   if not hmac.compare_digest(self.headers.get('X-Model-Token',''),token):return self.reply(403,{'error':'forbidden'})
   try:
    length=int(self.headers.get('Content-Length','0'))
    if not 0<length<=24*1024*1024:raise ValueError('请求长度无效')
    data=json.loads(self.rfile.read(length))
    if self.path=='/predict':out=engine.predict(data)
    elif self.path=='/explain':out=engine.explain(data)
    elif self.path=='/validation':out={'manifest':engine.manifest,'calibration':json.loads((ROOT/'models/annual-v2/calibration.json').read_text(encoding='utf-8')),'externalValidation':{'available':False,'reason':'未提供独立2025年度标签，禁止以内部验证替代'}}
    else:return self.reply(404,{'error':'not found'})
    self.reply(200,out)
   except (ValueError,TypeError,KeyError) as exc:self.reply(400,{'error':str(exc)})
   except Exception:
    traceback.print_exc()
    self.reply(500,{'error':'模型执行失败；请查看本机服务日志'})
  def log_message(self,*args):pass
 port=int(os.environ.get('WATER_PRODUCT_MODEL_PORT','18090'))
 print(f'Frozen model service: http://127.0.0.1:{port}',flush=True)
 ThreadingHTTPServer((os.environ.get('WATER_PRODUCT_MODEL_HOST','127.0.0.1'),port),Handler).serve_forever()
if __name__=='__main__':serve()
