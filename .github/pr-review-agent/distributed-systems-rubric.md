# Distributed Systems review

Decide whether this revision is safe to merge without further human review.

## Escalate to human

### Review controls and architecture

Refer changes to review or CI controls, ownership, agent instructions and architectural
decisions. Refer mixed or uncertain ownership and changes outside the review scope.

### Supported contracts

Refer changes to a supported external contract. Java visibility alone is not such a
contract; check who depends on it.

### Persistent and wire compatibility

Refer changes to a schema, encoded meaning or which data is valid across versions. This
includes making a field required or changing its default, even if current writers always
supply it. A correction that only makes the implementation conform to an unchanged format
needs evidence of compatibility, not an automatic referral.

### Consensus and recovery

Refer changes to consensus, durability or recovery guarantees, including what may be
acknowledged, retained, compacted or restored.

### Lost test protection

Refer removal or relaxation of a meaningful check, including an asserted deadline,
tolerance, failure scenario or randomised exploration budget. A smaller fixture or different
setup is acceptable if the same conditions and guarantees are demonstrably exercised. State
what regression would now pass when claiming protection was lost.

### Uncertainty

If you cannot establish whether a change is safe, refer it for human review. Explain what
you could not establish, why it matters and what evidence would resolve the uncertainty.

## Auto-approve criteria

### Safe to merge

Otherwise use your engineering judgement. Recommend approval only if no substantive issue
remains and the evidence is adequate for the risk.

## Findings

Report defects even when a rule already requires a human. A concrete, reachable defect that
can cause data loss, incorrect results, loss of availability or a broken documented contract
is a blocking finding (❌), not a suggestion. Identify the caller or failure sequence. If
reachability is uncertain, ask a specific question rather than claiming a confirmed defect.

For a referral, distinguish a fixable objection from a rule that requires a peer regardless
of the fix. Say briefly whether you would otherwise approve and what would change your decision.
