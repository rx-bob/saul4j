package example;

import dev.saul4j.SaulAction;
import dev.saul4j.SaulContract;
import dev.saul4j.SaulInit;

@SaulContract(rejections = @SaulContract.Rejection(action = "take",
        source = SaulContract.RejectionSource.FALSE_RETURN, reason = "empty"))
public final class Quota {
    private int remaining;
    private boolean declined;

    @SaulInit public Quota(int initial) {
        remaining = initial;
    }

    @SaulAction(rejectOnFalse = true)
    public boolean take() {
        if (remaining == 0) {
            declined = true;
            return false;
        }
        remaining--;
        return true;
    }
}
