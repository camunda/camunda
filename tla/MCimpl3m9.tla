---- MODULE MCimpl3m9 ----
EXTENDS ZeebeRaft
CONSTANTS s1, s2, s3
MCServer == {s1, s2, s3}
MCOwner == [t \in 1..3 |-> Nil]
MCSym == Permutations(MCServer)
====
