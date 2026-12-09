package com.waternet.backend.risk.product;
import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.BusinessException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RiskProductContractTest {
 @Test void rejectsInvalidScope(){assertThrows(BusinessException.class,()->new RiskProductService.Scope(2023,300,"","",null,null,"","","prob"));assertThrows(BusinessException.class,()->new RiskProductService.Scope(2024,300,"","",30,10,"","","prob"));}
 @Test void publishingRequiresRulePermission()throws Exception{assertEquals("api:risk:rules",RiskProductController.class.getMethod("publish",int.class).getAnnotation(RequirePermission.class).value());}
 @Test void batchDispatchRequiresDispositionPermission()throws Exception{assertEquals("api:risk:disposition",RiskProductController.class.getMethod("dispatchBatch",RiskProductController.BatchRequest.class).getAnnotation(RequirePermission.class).value());}
 @Test void unsafeSortIsNotSql(){var scope=new RiskProductService.Scope(2024,300,"","",null,null,"","","prob;DROP TABLE risk_pipe");assertEquals("prob",scope.sort());}
}
