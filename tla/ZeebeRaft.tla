----------------------------- MODULE ZeebeRaft -----------------------------
(* Raft with log compaction as implemented in io.atomix.raft (main, 4078143951e).
   msgs only grows, so every message can be lost, delayed, reordered and duplicated.
   Switches select the implemented behaviour or a deliberately broken one (sanity check). *)
EXTENDS Naturals, Sequences, FiniteSets, TLC
CONSTANTS Server, Nil, MaxTerm, MaxIndex,
  EmptyLogGrantsVote,   \* PassiveRole.isLogUpToDate: an empty log accepts every candidate
  CrashDuringInstall,   \* PassiveRole.onInstall: log reset first, snapshot persisted second
  CommitAnyTerm,        \* sanity: drop the current-term commit rule (Figure 8)
  NoLogCheck,           \* sanity: vote without comparing the logs
  MaxMsgs,              \* state constraint: at most this many distinct messages
  Owner                 \* Owner[t]: the only candidate of term t, or Nil if every server can be
VARIABLES term, vote, role, log, base, snapI, snapT, commit, msgs, chosen
vars == <<term, vote, role, log, base, snapI, snapT, commit, msgs, chosen>>
Quorums == {Q \in SUBSET Server : 2 * Cardinality(Q) > Cardinality(Server)}
Max(a, b) == IF a > b THEN a ELSE b
Min(a, b) == IF a < b THEN a ELSE b
Last(s) == base[s] + Len(log[s])
Has(s, i) == i > base[s] /\ i <= Last(s)
TermAt(s, i) == IF Has(s, i) THEN log[s][i - base[s]]
                ELSE IF i = snapI[s] THEN snapT[s] ELSE 0
Known(s, i) == Has(s, i) \/ i = snapI[s]
Send(m) == msgs' = msgs \cup {m}

Init == /\ term = [s \in Server |-> 1] /\ vote = [s \in Server |-> Nil]
        /\ role = [s \in Server |-> "F"] /\ log = [s \in Server |-> <<>>]
        /\ base = [s \in Server |-> 0] /\ snapI = [s \in Server |-> 0]
        /\ snapT = [s \in Server |-> 0] /\ commit = [s \in Server |-> 0]
        /\ msgs = {} /\ chosen = {}

(* the last entry as sent by the implementation: (0,0) if the log is empty, even with a snapshot *)
SentLastI(s) == IF log[s] = <<>> THEN 0 ELSE Last(s)
SentLastT(s) == IF log[s] = <<>> THEN 0 ELSE log[s][Len(log[s])]

Timeout(s) ==
  /\ role[s] # "L" /\ term[s] < MaxTerm /\ Owner[term[s] + 1] \in {Nil, s}
  /\ term' = [term EXCEPT ![s] = @ + 1] /\ vote' = [vote EXCEPT ![s] = s]
  /\ role' = [role EXCEPT ![s] = "C"]
  /\ Send([t |-> "rv", term |-> term[s] + 1, from |-> s, i |-> SentLastI(s), lt |-> SentLastT(s)])
  /\ UNCHANGED <<log, base, snapI, snapT, commit, chosen>>

UpToDate(s, i, lt) == NoLogCheck \/
  IF log[s] = <<>>
  THEN IF EmptyLogGrantsVote THEN TRUE
       ELSE lt > snapT[s] \/ (lt = snapT[s] /\ i >= snapI[s])
  ELSE lt > log[s][Len(log[s])] \/ (lt = log[s][Len(log[s])] /\ i >= Last(s))

HandleVote(s, m) ==
  /\ m.t = "rv" /\ m.from # s /\ m.term >= term[s]
  /\ LET v == IF m.term > term[s] THEN Nil ELSE vote[s]
         grant == v \in {Nil, m.from} /\ UpToDate(s, m.i, m.lt)
     IN /\ m.term > term[s] \/ (grant /\ vote[s] = Nil)
        /\ term' = [term EXCEPT ![s] = m.term]
        /\ vote' = [vote EXCEPT ![s] = IF grant THEN m.from ELSE v]
        /\ role' = [role EXCEPT ![s] = IF m.term > term[s] THEN "F" ELSE @]
        /\ IF grant THEN Send([t |-> "vg", term |-> m.term, from |-> s, to |-> m.from])
                    ELSE UNCHANGED msgs
  /\ UNCHANGED <<log, base, snapI, snapT, commit, chosen>>

BecomeLeader(s) ==
  /\ role[s] = "C" /\ Last(s) < MaxIndex
  /\ \E Q \in Quorums : /\ s \in Q
       /\ \A v \in Q \ {s} : [t |-> "vg", term |-> term[s], from |-> v, to |-> s] \in msgs
  /\ role' = [role EXCEPT ![s] = "L"]
  /\ log' = [log EXCEPT ![s] = Append(@, term[s])]     \* the initial entry
  /\ UNCHANGED <<term, vote, base, snapI, snapT, commit, msgs, chosen>>

ClientAppend(s) ==
  /\ role[s] = "L" /\ Last(s) < MaxIndex
  /\ log' = [log EXCEPT ![s] = Append(@, term[s])]
  /\ UNCHANGED <<term, vote, role, base, snapI, snapT, commit, msgs, chosen>>

SendAppend(s) ==
  /\ role[s] = "L"
  /\ \E p \in 0..Last(s) :
       /\ p = 0 => base[s] = 0
       /\ p > 0 => Known(s, p)
       /\ p >= base[s]
       /\ \E n \in p..Last(s) :
            Send([t |-> "ae", term |-> term[s], p |-> p, pt |-> TermAt(s, p),
                  es |-> SubSeq(log[s], p - base[s] + 1, n - base[s]), c |-> commit[s], from |-> s])
  /\ UNCHANGED <<term, vote, role, log, base, snapI, snapT, commit, chosen>>

HandleAppend(s, m) ==
  /\ m.t = "ae" /\ m.from # s /\ m.term >= term[s]
  /\ term' = [term EXCEPT ![s] = m.term]
  /\ vote' = [vote EXCEPT ![s] = IF m.term > term[s] THEN Nil ELSE @]
  /\ role' = [role EXCEPT ![s] = "F"]
  /\ LET n == m.p + Len(m.es)
         \* the previous entry is known, or it is the start of the log
         ok == IF m.pt = 0 THEN base[s] = 0 ELSE Known(s, m.p) /\ m.p >= base[s] /\ TermAt(s, m.p) = m.pt
         conflict == {i \in m.p+1..Min(n, Last(s)) : TermAt(s, i) # m.es[i - m.p]}
         new == IF conflict = {} /\ n <= Last(s) THEN log[s]
                ELSE SubSeq(log[s], 1, m.p - base[s]) \o m.es
     IN IF ok THEN
          /\ \A i \in conflict : i > commit[s]          \* RaftLog.deleteAfter refuses otherwise
          /\ log' = [log EXCEPT ![s] = new]
          /\ commit' = [commit EXCEPT ![s] = Max(@, Min(m.c, n))]
          /\ Send([t |-> "ack", term |-> m.term, from |-> s, i |-> n])
        ELSE UNCHANGED <<log, commit, msgs>>
  /\ UNCHANGED <<base, snapI, snapT, chosen>>

Commit(s) ==
  /\ role[s] = "L"
  /\ \E i \in commit[s]+1..Last(s) :
       /\ Has(s, i) /\ (CommitAnyTerm \/ TermAt(s, i) = term[s])
       /\ \E Q \in Quorums : s \in Q /\ \A f \in Q \ {s} :
            \E m \in msgs : m.t = "ack" /\ m.term = term[s] /\ m.from = f /\ m.i >= i
       /\ commit' = [commit EXCEPT ![s] = i]
       /\ chosen' = chosen \cup {<<j, TermAt(s, j), term[s]>> : j \in {k \in 1..i : Has(s, k)}}
  /\ UNCHANGED <<term, vote, role, log, base, snapI, snapT, msgs>>

(* snapshot of a committed index, with a compaction that keeps at least one entry *)
Snapshot(s) == \E i \in Max(snapI[s], base[s])+1..commit[s] : \E b \in {base[s], Min(i, Last(s) - 1)} :
  /\ Has(s, i) /\ b >= base[s]
  /\ snapI' = [snapI EXCEPT ![s] = i] /\ snapT' = [snapT EXCEPT ![s] = TermAt(s, i)]
  /\ base' = [base EXCEPT ![s] = b]
  /\ log' = [log EXCEPT ![s] = SubSeq(@, b - base[s] + 1, Len(@))]
  /\ UNCHANGED <<term, vote, role, commit, msgs, chosen>>

SendInstall(s) ==
  /\ role[s] = "L" /\ snapI[s] > 0
  /\ Send([t |-> "is", term |-> term[s], i |-> snapI[s], lt |-> snapT[s], from |-> s])
  /\ UNCHANGED <<term, vote, role, log, base, snapI, snapT, commit, chosen>>

HandleInstall(s, m) ==
  /\ m.t = "is" /\ m.from # s /\ m.term >= term[s]
  /\ m.i >= commit[s] /\ snapI[s] < m.i /\ ~(Has(s, m.i) /\ TermAt(s, m.i) = m.lt)
  /\ term' = [term EXCEPT ![s] = m.term]
  /\ vote' = [vote EXCEPT ![s] = IF m.term > term[s] THEN Nil ELSE @]
  /\ role' = [role EXCEPT ![s] = "F"] /\ log' = [log EXCEPT ![s] = <<>>]
  /\ \/ /\ snapI' = [snapI EXCEPT ![s] = m.i] /\ snapT' = [snapT EXCEPT ![s] = m.lt]
        /\ base' = [base EXCEPT ![s] = m.i] /\ commit' = [commit EXCEPT ![s] = m.i]
     \/ /\ CrashDuringInstall      \* log gone, old snapshot kept, StateUtil resets the first index
        /\ base' = [base EXCEPT ![s] = snapI[s]] /\ commit' = [commit EXCEPT ![s] = snapI[s]]
        /\ UNCHANGED <<snapI, snapT>>
  /\ UNCHANGED <<msgs, chosen>>

Restart(s) ==
  /\ role' = [role EXCEPT ![s] = "F"] /\ commit' = [commit EXCEPT ![s] = snapI[s]]
  /\ (role[s] # "F" \/ commit[s] # snapI[s])
  /\ UNCHANGED <<term, vote, log, base, snapI, snapT, msgs, chosen>>

Next == \E s \in Server : \/ Timeout(s) \/ BecomeLeader(s) \/ ClientAppend(s) \/ SendAppend(s)
          \/ Commit(s) \/ Snapshot(s) \/ SendInstall(s) \/ Restart(s)
          \/ \E m \in msgs : HandleVote(s, m) \/ HandleAppend(s, m) \/ HandleInstall(s, m)
Spec == Init /\ [][Next]_vars

ElectionSafety == \A a, b \in Server : role[a] = "L" /\ role[b] = "L" /\ term[a] = term[b] => a = b
StateMachineSafety == \A x, y \in chosen : x[1] = y[1] => x[2] = y[2]
LeaderCompleteness == \A s \in Server : role[s] = "L" => \A x \in chosen :
  x[3] < term[s] => snapI[s] >= x[1] \/ (Has(s, x[1]) /\ TermAt(s, x[1]) = x[2])
LogMatching == \A a, b \in Server : \A i \in 1..MaxIndex :
  Has(a, i) /\ Has(b, i) /\ TermAt(a, i) = TermAt(b, i) =>
    \A j \in 1..i : Has(a, j) /\ Has(b, j) => TermAt(a, j) = TermAt(b, j)
Symmetry == Permutations(Server)
Bound == Cardinality(msgs) <= MaxMsgs
=============================================================================
