# Wiki maintenance trial

Compare a conservative editor and an eager editor on [[Cases]].
Award one point per case if the editor makes exactly the supported change
or correctly leaves the wiki alone. Keep both outputs and record evidence
for each decision. The scores below are illustrative.

```clojure
(simmis.ui/show
 [[:table ["Editor" "Correct" "Total"]
   (mapv (fn [[label outcomes]] [label (count (filter true? outcomes)) (count outcomes)])
         [["Conservative" [true true false]] ["Eager" [true false true]]])]])
```

What does the tie conceal? Review the proposal before changing the protocol.
