package io.cloudweave.reservation;

import org.apache.seata.rm.tcc.api.BusinessActionContext;
import org.apache.seata.rm.tcc.api.BusinessActionContextParameter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@ConditionalOnProperty(name = "cw.reservation.role", havingValue = "model")
public class ModelBranch extends ReservationBranch implements ModelBudget {
    public ModelBranch(ReservationStore store) {
        super(store);
    }

    // Seata 2.7 inspects the target as well as the interface for the saved callback parameters.
    @Override
    public boolean hold(BusinessActionContext context,
                        @BusinessActionContextParameter("project") String project,
                        @BusinessActionContextParameter("run") String run,
                        long tokens) {
        return reserve(context, project, run, tokens, tokens);
    }
}
