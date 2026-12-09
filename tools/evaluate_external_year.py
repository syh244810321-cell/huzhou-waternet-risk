"""Evaluate frozen predictions against an explicitly supplied complete independent cohort. Never trains."""
from pathlib import Path
import argparse,json,hashlib,sys
import numpy as np,pandas as pd
from sklearn.metrics import roc_auc_score,average_precision_score,brier_score_loss,log_loss
sys.path.insert(0,str(Path(__file__).resolve().parent))
from product_model_service import FrozenEngine
import pipe_burst_forecast_v2 as v

def main():
 p=argparse.ArgumentParser();p.add_argument('--pipes',type=Path,required=True);p.add_argument('--labels',type=Path,required=True);p.add_argument('--year',type=int,default=2025);p.add_argument('--snapshot-year',type=int,required=True);p.add_argument('--source-description',required=True);p.add_argument('--independent-labels',action='store_true',required=True);p.add_argument('--output',type=Path,default=Path('reports/external-2025.json'));a=p.parse_args()
 if a.year<=2024 or a.snapshot_year not in (2024,a.year):p.error('Target year must exceed 2024; snapshot year must be 2024 or target year')
 labels=pd.read_csv(a.labels,dtype={'pipe_no':str});required={'pipe_no','year','burst'}
 if not required.issubset(labels) or labels.empty or labels.pipe_no.isna().any() or labels.pipe_no.duplicated().any():p.error('Labels require unique complete pipe_no,year,burst cohort')
 if not labels.year.eq(a.year).all() or not labels.burst.isin([0,1]).all() or labels.burst.nunique()!=2:p.error('Labels must contain both 0 and 1 and exactly the requested year')
 frame=v.read_pipes(a.pipes,a.snapshot_year);rows=[]
 for _,r in frame.iterrows():
  attrs={k:(None if pd.isna(r[k]) else r[k]) for k in v.FEATURES};attrs['PIPEAGE']=float(attrs['PIPEAGE'])+2024-a.snapshot_year
  rows.append({'pipeId':str(r['ID']),'pipeNo':str(r['BH']),'attributes':attrs})
 if set(labels.pipe_no)!=set(r['pipeNo'] for r in rows):p.error('Complete cohort required: attribute pipe numbers and label pipe numbers must match exactly')
 engine=FrozenEngine();prediction=engine.predict({'year':a.year,'rows':rows});ranked=pd.DataFrame(prediction.pop('items')).set_index('pipeNo').loc[labels.pipe_no];y=labels.burst.to_numpy();rank=ranked.rankScore.to_numpy();k=max(1,int(np.ceil(len(y)*engine.manifest['decisionFraction'])));top=np.argsort(-rank,kind='stable')[:k];m={'rows':len(y),'positives':int(y.sum()),'rocAuc':float(roc_auc_score(y,rank)),'averagePrecision':float(average_precision_score(y,rank)),'quota':k,'hitsAtQuota':int(y[top].sum()),'precisionAtQuota':float(y[top].mean()),'recallAtQuota':float(y[top].sum()/y.sum())}
 if prediction['probabilityCalibrated']:
  prob=ranked.calibratedProbability.to_numpy();m.update(brier=float(brier_score_loss(y,prob)),logLoss=float(log_loss(y,prob)))
 out={'year':a.year,'snapshotYear':a.snapshot_year,'independence':'Declared by the supplied source; not independently certified by this program','sourceDescription':a.source_description,'labelsSha256':hashlib.sha256(a.labels.read_bytes()).hexdigest(),'attributesSha256':hashlib.sha256(a.pipes.read_bytes()).hexdigest(),'model':prediction,'metrics':m,'trainingPerformed':False};a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(out,ensure_ascii=False,indent=2),encoding='utf-8');print(json.dumps(m,ensure_ascii=False))
if __name__=='__main__':main()
