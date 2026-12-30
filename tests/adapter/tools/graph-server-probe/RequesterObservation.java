package org.gtlcore.test;

import com.almostreliable.merequester.requester.RequesterBlockEntity;
import com.almostreliable.merequester.requester.StorageManager;
import com.almostreliable.merequester.requester.status.StatusState;

/** Side-effect-free observations shared by the historical stall and current repair probes. */
final class RequesterObservation {
    private RequesterObservation() {}

    static StatusState first(RequesterBlockEntity requester) throws ReflectiveOperationException {
        // ME Requester maps REQUEST and PLAN to IDLE on the client. Only the server array
        // distinguishes an actual idle slot from a planner that hasn't finished yet.
        var field = RequesterBlockEntity.class.getDeclaredField("requestStatus");
        field.setAccessible(true);
        return ((StatusState[]) field.get(requester))[0];
    }

    static long pending(StorageManager.Storage storage) {
        var snapshot = storage.serialize();
        if (!snapshot.m_128425_("pending_amount", 4)) throw new AssertionError("No pending long in ME Requester storage");
        return snapshot.m_128454_("pending_amount");
    }
}
