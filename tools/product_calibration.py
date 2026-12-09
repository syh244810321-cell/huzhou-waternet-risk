"""Nested road-group calibration on 2024 samples only. Never uses future-year labels."""
from __future__ import annotations
import json,sys,time
from pathlib import Path
import numpy as np
import pandas as pd
from sklearn.model_selection import StratifiedGroupKFold
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import brier_score_loss,log_loss,roc_auc_score,average_precision_score
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT))
from tools import pipe_burst_forecast_v2 as v

def scores(models,frame):return v.rank_scores({'base_model':models[0],'static_model':models[1]},frame)
def metrics(y,p):return {'brier':float(brier_score_loss(y,p)),'logLoss':float(log_loss(y,p)),'rocAuc':float(roc_auc_score(y,p)),'averagePrecision':float(average_precision_score(y,p))}
def main():
 start=time.time();frame=v.read_pipes(v.previous.DEFAULT_PIPES,2024);counts=v.previous.event_counts(v.previous.DEFAULT_EVENTS,2024)
 y=frame['ID'].map(counts).fillna(0).gt(0).astype(int).to_numpy();groups=frame['SZDL'].fillna('未知道路').astype(str).to_numpy()
 assert len(set(groups))>=5 and not set(v.FEATURES)&v.FORBIDDEN
 rank=np.zeros(len(y));calp=np.zeros(len(y));raw=np.zeros(len(y));baseline=np.zeros(len(y));folds=[]
 outer=StratifiedGroupKFold(n_splits=5,shuffle=True,random_state=20261130)
 for fold,(train,test) in enumerate(outer.split(frame,y,groups),1):
  assert not set(groups[train])&set(groups[test]);inner_scores=np.zeros(len(train));sub=frame.iloc[train];sy=y[train];sg=groups[train]
  for a,b in StratifiedGroupKFold(n_splits=3,shuffle=True,random_state=20261130+fold).split(sub,sy,sg):
   assert not set(sg[a])&set(sg[b]);models=v.fit_models(sub.iloc[a],sy[a]);inner_scores[b]=scores(models,sub.iloc[b])
  calibrator=LogisticRegression(C=10,max_iter=1000).fit(inner_scores.reshape(-1,1),sy)
  models=v.fit_models(frame.iloc[train],y[train]);rank[test]=scores(models,frame.iloc[test]);calp[test]=calibrator.predict_proba(rank[test].reshape(-1,1))[:,1]
  raw[test]=models[0].predict_proba(frame.iloc[test][v.BASE_FEATURES])[:,1];baseline[test]=sy.mean()
  k=max(1,int(np.ceil(len(test)*y.mean())));hit=int(y[test][np.argsort(-rank[test],kind='stable')[:k]].sum())
  folds.append({'fold':fold,'train':len(train),'test':len(test),'positive':int(y[test].sum()),'quota':k,'hits':hit,'calibration':metrics(y[test],calp[test]),'roadGroupsDisjoint':True})
  print('Completed outer fold',fold,'hits',hit,'/',k,flush=True)
 final=LogisticRegression(C=10,max_iter=1000).fit(rank.reshape(-1,1),y)
 manifest=json.loads((ROOT/'models/annual-v2/model-manifest.json').read_text(encoding='utf-8'));cm=metrics(y,calp);bm=metrics(y,baseline)
 enabled=bool(cm['brier']<bm['brier'] and cm['logLoss']<bm['logLoss'] and final.coef_[0,0]>0)
 bins=[]
 for indices in np.array_split(np.argsort(calp),10):bins.append({'n':len(indices),'meanEstimate':float(calp[indices].mean()),'observedRate':float(y[indices].mean())})
 out={'version':'sigmoid-road-nested-20261130','enabled':enabled,'modelSha256':manifest['modelSha256'],'coefficient':float(final.coef_[0,0]),'intercept':float(final.intercept_[0]),'rows':len(y),'positive':int(y.sum()),'trainingYear':2024,'futureLabelsUsed':False,'method':'5 outer road groups, 3 inner road groups; inner OOF sigmoid; outer held-out evaluation','calibrated':cm,'constantPrevalenceBaseline':bm,'catBoostARawProbability':metrics(y,raw),'folds':folds,'reliability':bins,'ece':float(sum(b['n']*abs(b['meanEstimate']-b['observedRate']) for b in bins)/len(y)),'elapsedSeconds':round(time.time()-start,2),'scope':'2024 同源构造样例内部校准，不能代替 2025 独立年度检验'}
 (ROOT/'models/annual-v2/calibration.json').write_text(json.dumps(out,ensure_ascii=False,indent=2),encoding='utf-8')
 d=ROOT/'local-runtime/model-evaluation';d.mkdir(parents=True,exist_ok=True);pd.DataFrame({'pipe_id':frame['ID'],'pipe_no':frame['BH'],'label2024':y,'oofRankScore':rank,'outerHeldOutProbability':calp}).to_csv(d/'nested-oof-2024.csv',index=False)
 print(json.dumps({'calibrationEnabled':enabled,'calibrated':cm,'baseline':bm,'elapsed':out['elapsedSeconds']}),flush=True)
if __name__=='__main__':main()
