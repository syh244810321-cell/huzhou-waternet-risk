import { http, request } from '@/utils/request'
import type { PriorityItem, RiskSummary, DispositionActionPayload } from './risk'
export interface ProductScope { year:number; minDiameter:number; material:string; road:string; minAge?:number; maxAge?:number; level:string; q:string; sort:string }
export interface Decision { pipeNo:string; year:number; batchId:string; sourceRevision:string; ruleVersion:number; engine:string; generatedAt:string;evaluatedAt?:string; road:string; material:string; diameter:number; age:number; ruleScore:number; level:string; modelRankScore:number|null; calibratedProbability:number|null; priority:string; ownerRole:string; windowHours:number; dueAt:string; recommendation:string; engineeringAdvice:string; steps:string[]; acceptance:string[]; constraints:string[]; ruleEvidence:any[]; alternatives:any; knowledgeActions:any[]; mechanism?:string[]; knowledgeVersion:number; modelMetadata:any; modelExplanation?:any; explanationUnavailable?:string }
export interface Workspace {materials:string[];summary:RiskSummary;items:PriorityItem[];metadata:{batch_id:string;stale:boolean;source_revision:string;model_metadata?:any;data_scope:string}}
export interface InspectionPlan {batchId:string;year:number;quota:number;eligible:number;excludedActive:number;items:Decision[];policy:string}
export const fetchWorkspace=(scope:ProductScope)=>request<Workspace>(http.get('/api/risk/product/workspace',{params:scope}))
export const publishAssessment=(year:number)=>request<any>(http.post('/api/risk/product/publish',null,{params:{year},timeout:180000}))
export const fetchDecision=(pipeNo:string,year:number)=>request<Decision>(http.get('/api/risk/product/decision',{params:{pipeNo,year},timeout:30000}))
export const createInspectionPlan=(scope:ProductScope,quota:number)=>request<InspectionPlan>(http.post('/api/risk/product/inspection-plan',{scope,quota},{timeout:120000}))
export const dispatchDecisionBatch=(year:number,batchId:string,pipeNos:string[],assignment:DispositionActionPayload)=>request<{items:any[];success:number;failed:number}>(http.post('/api/risk/product/dispatch-batch',{year,batchId,pipeNos,assignment},{timeout:120000}))

export interface PipeSuggestionRow {pipe_id:number;pipe_no:string;road:string|null}
/** 管段编号/道路联想：复用风险管段列表接口（同一 q 同时匹配管号与道路） */
export const fetchPipeSuggestions=(q:string,size=30)=>request<{total:number;items:PipeSuggestionRow[]}>(http.get('/api/risk/pipes',{params:{q,page:1,size}}))
export interface RankReason {pipeNo:string;batchId:string;modelReason:string;ruleReason:string;explanationAvailable:boolean;modelEvidence:any[];ruleEvidence:any[]}
export const fetchRankReasons=(year:number,batchId:string,pipeNos:string[])=>request<{batchId:string;items:RankReason[];caveat:string}>(http.post('/api/risk/product/rank-reasons',{year,batchId,pipeNos},{timeout:60000}))
