# Migrating reflection-based rejection checks

Previously, the exception filter classified both insufficient funds and a frozen
account as rejected transitions.

```java
@SaulContract(rejectedExceptions = {IllegalArgumentException.class})
```

Add an operation-specific mapping for each rejection. When the service uses the
same exception class for multiple reasons, give the exception a stable code
independent of its diagnostic message.

```java
final class WithdrawalDenied extends IllegalArgumentException implements SaulRejectionCode {
    private final String code;

    WithdrawalDenied(String code, String message) {
        super(message);
        this.code = code;
    }

    @Override public String rejectionCode() {
        return code;
    }
}

@SaulContract(
    laws = "contracts/Account.laws.saul",
    proof = "contracts/Account.proof.saul",
    machine = "Account",
    rejectedExceptions = {IllegalArgumentException.class},
    rejections = {
        @SaulContract.Rejection(action = "withdraw", exception = WithdrawalDenied.class,
                code = "FROZEN", reason = "account_frozen"),
        @SaulContract.Rejection(action = "withdraw", exception = WithdrawalDenied.class,
                code = "FUNDS", reason = "insufficient_funds")
    }
)
class AccountFixture {
    // Existing @SaulSubject factory.
}
```

The service throws `new WithdrawalDenied("FROZEN", "Account is frozen")` or
`new WithdrawalDenied("FUNDS", "Insufficient funds for this withdrawal")`.
A mapping can omit `code` when the exception type uniquely identifies the
reason in that operation. Omit `action` to map a constructor or factory
rejection.

For an action already annotated with `@SaulAction(rejectOnFalse = true)` or
`@SaulAction(rejectOnEmpty = true)`, set the mapping's `source` to
`FALSE_RETURN` or `EMPTY_RETURN` and supply the matching Saul reason.

An init factory can also map `false` or `Optional.empty()`. Omit `action`
and configure the matching source on the contract. Declare the subject using
`@SaulSubject(subjectType = Account.class)` when the factory's return type is a
wrapper or allows both a boolean sentinel and an Account. On success, return
the subject directly or in a non-empty `Optional`.

A matching rejection requires the exact reason. The runner also reads the
service fields after a rejected action and checks that they match the prior
state. When the exception filter classifies a rejection and no mapping applies,
the verdict reports a missing reason.
