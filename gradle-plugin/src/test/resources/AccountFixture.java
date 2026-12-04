import dev.saul4j.SaulContract;
import dev.saul4j.SaulReplayScope;
import dev.saul4j.SaulTransition;
import dev.saul4j.SaulVerifier;
import dev.saul4j.generated.AccountAdapter;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

class AccountFixture implements AccountAdapter<AccountFixture.Account> {
    @Test
    void generatedAdapterVerifies() {
        SaulVerifier.verify(new Subject());
    }

    @SaulContract(laws = "/contracts/Account.laws.saul", proof = "/contracts/Account.proof.saul",
            machine = "Account", traces = 10, maxSteps = 10)
    static class Subject extends AccountFixture {}

    static class Account {
        BigInteger balance;
        final BigInteger min;
        boolean frozen;

        Account(BigInteger balance, BigInteger min) {
            this.balance = balance;
            this.min = min;
        }
    }

    @Override public SaulTransition<Account> initialize(InitArgs args, SaulReplayScope scope) {
        if (args.initial().compareTo(args.min()) < 0) return SaulTransition.rejected("below_minimum");
        return SaulTransition.accepted(new Account(args.initial(), args.min()));
    }

    @Override public SaulTransition<Account> deposit(Account account, DepositArgs args) {
        if (account.frozen) return SaulTransition.rejected("account_frozen");
        if (args.amount().signum() == 0) return SaulTransition.rejected("zero_deposit");
        account.balance = account.balance.add(args.amount());
        return SaulTransition.accepted(account);
    }

    @Override public SaulTransition<Account> withdraw(Account account, WithdrawArgs args) {
        if (account.frozen) return SaulTransition.rejected("account_frozen");
        BigInteger balance = account.balance.subtract(args.amount());
        if (balance.compareTo(account.min) < 0) return SaulTransition.rejected("insufficient_funds");
        account.balance = balance;
        return SaulTransition.accepted(account);
    }

    @Override public SaulTransition<Account> freeze(Account account) {
        account.frozen = true;
        return SaulTransition.accepted(account);
    }

    @Override public Observation observe(Account account) {
        return State.builder().balance(account.balance).minBalance(account.min).frozen(account.frozen).build();
    }
}
