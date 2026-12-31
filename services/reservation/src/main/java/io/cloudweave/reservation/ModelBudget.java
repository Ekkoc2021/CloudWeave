package io.cloudweave.reservation;

import org.apache.seata.rm.tcc.api.BusinessActionContext;
import org.apache.seata.rm.tcc.api.BusinessActionContextParameter;
import org.apache.seata.rm.tcc.api.LocalTCC;
import org.apache.seata.rm.tcc.api.TwoPhaseBusinessAction;

@LocalTCC
public interface ModelBudget {
    @TwoPhaseBusinessAction(name = "cwModelBudgetV1", commitMethod = "confirm", rollbackMethod = "cancel")
    boolean hold(BusinessActionContext context,
                 @BusinessActionContextParameter(paramName = "project") String project,
                 @BusinessActionContextParameter(paramName = "run") String run,
                 long tokens);

    boolean confirm(BusinessActionContext context);

    boolean cancel(BusinessActionContext context);
}
