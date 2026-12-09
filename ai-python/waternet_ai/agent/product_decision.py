"""Grounded decision answers, entirely on local read-only product tools."""
from __future__ import annotations
import re,time
from urllib.parse import urlencode

def answer_if_decision(question,context,history,tools):
 if not re.search(r'决策|建议|怎么处置|如何处置|怎么处理|优先排查|巡检计划|改造方案|处理方案|优先巡检',question):return None
 if re.search(r'密码|密钥|token|删除|直接关阀|立即关阀|替我派单|直接派单',question,re.I):return None
 years=re.findall(r'20\d{2}',question);year=int(years[-1]) if years else int(context.get('year') or 2024)
 ids=list(dict.fromkeys(re.findall(r'SGD\d{8}',question.upper())))
 if len(ids)>1:return _response('请一次选择一个管段生成决策；批量巡检请使用风险评估页的巡检名额。',[],[],True,tools)
 pipe=ids[0] if ids else context.get('pipeNo')
 if not pipe and re.search(r'这条|这个管|它',question):
  prior=' '.join(str(m.get('content','')) for m in history[-4:] if m.get('role')=='user');found=re.findall(r'SGD\d{8}',prior.upper());pipe=found[-1] if found else None
 if pipe:
  result=tools._get('risk_decision','/api/agent/tools/decision',{'pipeNo':pipe,'year':year})
  if not result.ok:return _response('当前不能生成可靠决策：'+result.error,[],['请检查权限与评估批次；未据此生成施工或派单建议。'],True,tools)
  return _single(result.data,tools)
 if re.search(r'巡检计划|优先排查|优先巡检|先查|前\s*\d+',question):
  k=re.search(r'(?:前|名额|安排|排查|巡检)\s*(\d{1,3})',question);quota=int(k.group(1)) if k else 5
  result=tools._get('risk_decision_plan','/api/agent/tools/decision-plan',{'year':year,'quota':quota})
  if not result.ok:return _response('当前不能生成巡检计划：'+result.error,[],[],True,tools)
  d=result.data;items=d.get('items') or [];lines=[f"{year} 年 DN300 及以上巡检建议（名额 {quota}，排除在办派单 {d.get('excludedActive',0)} 条）："]
  for i,item in enumerate(items,1):lines.append(f"{i}. {item['pipeNo']}｜{item.get('road') or '道路待核对'}｜{item['level']}｜{item['windowHours']} 小时内｜{item['ownerRole']}。{item['recommendation']}")
  lines+=['建议先核对班组容量，在风险评估页审阅后确认派单。问答未创建工单。',d.get('policy','')]
  return _response('\n'.join(lines),[{'label':'评估批次','value':str(d['batchId']),'source':'risk_product_batch'}],['2024 构造样例内部验证；不是实际未来年度爆管率。'],False,tools,[{'label':'审阅巡检计划','route':'/risk/overview?'+urlencode({'year':year})}])
 return _response('请提供管段编号（如 SGD01533306），或问“给出2024年前5条优先巡检计划”。我会给出依据、行动顺序、责任角色、时限及验收条件。',[],[],False,tools)

def _single(d,tools):
 lines=[f"【{d['priority']} · {d['level']}】{d['pipeNo']}（{d['year']} 年评估）",'决策建议：'+d['recommendation'],f"责任：{d['ownerRole']}；建议 {d['windowHours']} 小时内完成现场核验（可调整的项目排班建议）。",f"依据：规则分 {d['ruleScore']}；CatBoost 排序分 {d.get('modelRankScore')}（不是概率）。"]
 if d.get('calibratedProbability') is not None:lines.append(f"内部校准估计 {100*float(d['calibratedProbability']):.2f}%：仅代表2024构造样例同源校准，不能视为未来实测概率。")
 causes=d.get('ruleEvidence') or []
 if causes:lines.append('规则主要贡献：'+'；'.join(f"{c['item']} {c['score']}/{c['max']}" for c in causes[:3])+'。规则贡献不等于模型 SHAP 或因果。')
 lines.append('行动顺序：');lines += [f"{i}. {step}" for i,step in enumerate(d['steps'],1)]
 lines += ['工程备选：'+str(d.get('engineeringAdvice') or '未命中知识规则，需专项复核'),str(d.get('alternatives',{}).get('decision_reason','')),'验收条件：'+'；'.join(d['acceptance']),'本次仅生成建议，未派单；请在风险评估页审阅并选择处理人。']
 evidence=[{'label':'评估批次','value':str(d['batchId']),'source':'risk_product_batch'},{'label':'属性版本','value':str(d['sourceRevision']),'source':'risk_pipe'},{'label':'规则 / 知识版本','value':f"{d['ruleVersion']} / {d.get('knowledgeVersion')}",'source':'published rules'}]
 out=_response('\n'.join(lines),evidence,d['constraints'],False,tools,[{'label':'审阅决策并生成工单草稿','route':'/risk/overview?'+urlencode({'decision':d['pipeNo'],'year':d['year']})}]);out['decision']=d;return out

def _response(text,evidence,caveats,degraded,tools,actions=None):
 return {'answer':text,'intent':'risk_decision','skill':'D1','refused':False,'degraded':degraded,'evidence':evidence,'citations':[],'caveats':caveats,'actions':actions or [],'suggestedQuestions':['给出2024年前5条优先巡检计划','SGD01533306的处置建议是什么？'],'meta':{'model':'local-catboost-and-published-knowledge','toolCalls':tools.calls,'chunkIds':[]},'slots':{}}
