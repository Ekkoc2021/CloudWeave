package io.cloudweave.compat;

import org.apache.seata.rm.tcc.api.BusinessActionContext;
import org.apache.seata.rm.tcc.api.BusinessActionContextParameter;
import org.apache.seata.rm.tcc.api.LocalTCC;
import org.apache.seata.rm.tcc.api.TwoPhaseBusinessAction;

@LocalTCC
public interface ReservationAction {
    @TwoPhaseBusinessAction(name = "cwCompatibilityHold", commitMethod = "confirm", rollbackMethod = "cancel")
    boolean hold(BusinessActionContext context,
                 @BusinessActionContextParameter(paramName = "resource") String resource,
                 int amount);

    boolean confirm(BusinessActionContext context);

    boolean cancel(BusinessActionContext context);
}
