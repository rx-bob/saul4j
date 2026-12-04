# Generated integer types

The generator uses `BigInteger` for Saul integers by default. Pass
`--numeric-mode compact` to `ContractGenerator` to choose smaller Java types
for bounded integers. The Java API accepts
`ContractGenerator.NumericMode.COMPACT` before the output directory argument.
Use `--numeric-mode big-integer` to select the default explicitly.

Compact mode uses `int` when both bounds fit a signed 32-bit integer, then
`long` when both fit a signed 64-bit integer. Wider ranges and unbounded
`Nat` or `Int` use `BigInteger`. Generic types use the boxed equivalents,
such as `Map<Topic, Integer>`.

The mode changes generated Java signatures. Regenerate the adapter and
recompile its consumers when changing modes. The portable integer encoding
and native range checks are the same in both modes.
