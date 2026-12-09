"""Backfill only missing frozen-model B fields from the matching original attribute workbook."""
import argparse,importlib.util,os,json
from pathlib import Path
import psycopg2
ROOT=Path(__file__).resolve().parents[1]
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--confirm-db',required=True);parser.add_argument('--apply',action='store_true');a=parser.parse_args()
 if not os.getenv('PGDATABASE') or os.getenv('PGDATABASE')!=a.confirm_db:parser.error('Explicit PGDATABASE and --confirm-db must match')
 spec=importlib.util.spec_from_file_location('risk_import',ROOT/'db/_import_risk_data.py');module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);attrs=module.load_pipe_attrs();updated=0
 with psycopg2.connect() as c:
  with c.cursor() as q:
   q.execute('select current_database()');assert q.fetchone()[0]==a.confirm_db
   q.execute('SELECT pipe_id,pipe_no,source_attributes FROM risk_pipe FOR UPDATE' if a.apply else 'SELECT pipe_id,pipe_no,source_attributes FROM risk_pipe')
   for pid,no,source in q.fetchall():
    original=attrs.get(no)
    if not original or original['pipe_id']!=pid:continue
    extra={k:original['source_attributes'][k] for k in ('QDMS','ZDMS','ISSUB') if k not in source}
    if extra:
     updated+=1
     if a.apply:q.execute('UPDATE risk_pipe SET source_attributes=source_attributes || %s::jsonb WHERE pipe_id=%s AND pipe_no=%s',(json.dumps(extra),pid,no))
 print(json.dumps({'matchedRowsWithMissingFields':updated,'applied':a.apply,'overwrittenExistingValues':False}))
if __name__=='__main__':main()
