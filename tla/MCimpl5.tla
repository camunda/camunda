---- MODULE MCimpl5 ----
EXTENDS ZeebeRaft
CONSTANTS s1, s2, s3, s4, s5
MCServer == {s1, s2, s3, s4, s5}
MCOwner == [t \in 1..3 |-> CASE t = 2 -> s1 [] t = 3 -> s5 [] OTHER -> Nil]
MCSym == Permutations(MCServer)
====
