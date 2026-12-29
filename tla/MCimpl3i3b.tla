---- MODULE MCimpl3i3b ----
EXTENDS ZeebeRaft
CONSTANTS s1, s2, s3
MCServer == {s1, s2, s3}
MCOwner == [t \in 1..3 |-> CASE t = 2 -> s1 [] t = 3 -> s3 [] OTHER -> Nil]
MCSym == Permutations(MCServer)
====
