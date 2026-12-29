---- MODULE MCsanityFig8 ----
EXTENDS ZeebeRaft
CONSTANTS s1, s2, s3
MCServer == {s1, s2, s3}
MCOwner == [t \in 1..5 |-> CASE t = 2 -> s1 [] t = 3 -> s2 [] t = 4 -> s1 [] t = 5 -> s2 [] OTHER -> Nil]
MCSym == Permutations(MCServer)
====
