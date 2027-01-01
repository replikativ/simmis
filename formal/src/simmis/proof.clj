(ns simmis.proof
  (:require [ansatz.core :as a]
            [simmis.model]))

(a/theorem accept-valid [s :- Interest, stamp :- Nat, version :- Nat]
  (=> (valid-view s) (valid-view (accept s stamp version)))
  (intro ok)
  (cases h (Bool.and (current s stamp) (Nat.ble (:basis s) version)))
  (simp [accept h])
  (exact ok)
  (simp [accept h valid-view])
  (simp [current] at h)
  (exact (And.left h)))

(a/theorem observe-valid [s :- Interest, event :- Notice]
  (=> (valid-view s) (valid-view (observe s event)))
  (intro ok)
  (cases event)
  (case (replace g) (simp [observe valid-view]))
  (case (snapshot t v) (exact (accept-valid s t v ok)))
  (case (delta t b v)
    (cases h (Bool.and (:shown s) (Bool.and (Nat.beq b (:basis s)) (Nat.ble (+ b 1) v))))
    (simp [observe h])
    (exact ok)
    (simp [observe h])
    (exact (accept-valid s t v ok))))

(a/theorem observation-trace [s :- Interest, events :- (List Notice)]
  (=> (valid-view s) (valid-view (observe-all s events)))
  (induction events generalizing s)
  (case nil (intro ok) (simp [observe-all ok]))
  (case (cons e es ih)
    (intro ok)
    (exact (ih (observe s e) (observe-valid s e ok)))))

(a/theorem isolated-step [h :- Host, e :- Action]
  (=> (= (:live h) false)
      (And (= (:live (admit h e)) false) (= (:count (admit h e)) (:count h))))
  (intro sim)
  (cases e)
  (all_goals (simp [admit sim])))

(a/theorem isolated-trace [h :- Host, events :- (List Action)]
  (=> (= (:live h) false) (= (:count (run-host h events)) (:count h)))
  (induction events generalizing h)
  (case nil (intro sim) (simp [run-host]))
  (case (cons e es ih)
    (intro sim)
    (have step := (isolated-step h e sim))
    (exact (Eq.trans (ih (admit h e) (And.left step)) (And.right step)))))

(a/theorem fork-isolated [h :- Host, events :- (List Action)]
  (= (:count (run-host (admit h Action.fork) events)) (:count h))
  (have sim (= (:live (admit h Action.fork)) false)) (rfl)
  (exact (isolated-trace (admit h Action.fork) events sim)))

(a/theorem accepted-basis [s :- Interest, t :- Nat, v :- Nat]
  (<= (:basis s) (:basis (accept s t v)))
  (cases h (Bool.and (current s t) (Nat.ble (:basis s) v)))
  (simp [accept h])
  (simp [accept h])
  (simp only [Bool.and_eq_true] at h)
  (exact (Nat.le_of_ble_eq_true (And.right h))))

(a/theorem observed-progress [s :- Interest, e :- Notice]
  (=> (= (:epoch (observe s e)) (:epoch s))
      (<= (:basis s) (:basis (observe s e))))
  (cases e)
  (case (replace g) (intro same) (simp only [observe] at same) (omega))
  (case (snapshot t v) (intro same) (exact (accepted-basis s t v)))
  (case (delta t b v)
    (intro same)
    (cases h (Bool.and (:shown s) (Bool.and (Nat.beq b (:basis s)) (Nat.ble (+ b 1) v))))
    (simp [observe h])
    (simp [observe h])
    (exact (accepted-basis s t v))))

(a/theorem dispatch-requires-authority [h :- Host, t :- Nat]
  (=> (Not (= (:count (admit h (Action.dispatch t))) (:count h)))
      (And (= (:live h) true) (And (= (:right h) true) (= t (:generation h)))))
  (cases ok (Bool.and (:live h) (Bool.and (:right h) (Nat.beq t (:generation h)))))
  (simp [admit ok])
  (intro changed)
  (simp [] at ok)
  (exact ok))

(a/theorem claimed-step [h :- Host, e :- Action]
  (=> (= (:count h) 1) (= (:count (claim-slot h e)) 1))
  (intro claimed)
  (cases e)
  (all_goals (simp [claim-slot admit claimed])))

(a/theorem claimed-stays-claimed [h :- Host, events :- (List Action)]
  (=> (= (:count h) 1) (= (:count (replay-slot h events)) 1))
  (induction events generalizing h)
  (case nil (intro claimed) (simp [replay-slot claimed]))
  (case (cons e es ih)
    (intro claimed)
    (exact (ih (claim-slot h e) (claimed-step h e claimed)))))

(a/theorem slot-step [h :- Host, e :- Action]
  (=> (<= (:count h) 1) (<= (:count (claim-slot h e)) 1))
  (intro bound)
  (cases e)
  (case (policy r) (exact bound))
  (case fork (exact bound))
  (case (dispatch t)
    (cases zero (Nat.beq (:count h) 0))
    (simp [claim-slot zero])
    (exact bound)
    (cases ok (Bool.and (:live h) (Bool.and (:right h) (Nat.beq t (:generation h)))))
    (simp [claim-slot zero admit ok])
    (exact bound)
    (simp [claim-slot zero admit ok])
    (simp [] at zero)
    (omega)))

(a/theorem slot-at-most-once [h :- Host, events :- (List Action)]
  (=> (<= (:count h) 1) (<= (:count (replay-slot h events)) 1))
  (induction events generalizing h)
  (case nil (intro bound) (simp [replay-slot bound]))
  (case (cons e es ih)
    (intro bound)
    (exact (ih (claim-slot h e) (slot-step h e bound)))))

(a/theorem acceptance-requires-review [o :- Bool, a :- Bool, t :- Nat, s :- Nat, b :- Nat, l :- Nat]
  (=> (= (accept-cut o a t s b l) true)
      (And (= o true) (And (= a true) (And (= t s) (= b l)))))
  (cases o)
  (all_goals (cases a))
  (all_goals (simp [accept-cut])))

(a/theorem stopped-step [s :- Hire, e :- Startup]
  (=> (= (:stopped s) true)
      (And (= (:stopped (startup-step s e)) true)
           (= (:spawn (startup-step s e)) (:spawn s))))
  (intro stop)
  (cases e)
  (case mark (simp [startup-step]))
  (case lookup (simp [startup-step stop]))
  (case register (simp [startup-step stop]))
  (case check
    (cases h (:registered s))
    (all_goals (simp [startup-step stop h]))))

(a/theorem stopped-hire [s :- Hire, events :- (List Startup)]
  (=> (= (:stopped s) true)
      (= (:spawn (startup-trace s events)) (:spawn s)))
  (induction events generalizing s)
  (case nil (intro stop) (simp [startup-trace]))
  (case (cons e es ih)
    (intro stop)
    (have step := (stopped-step s e stop))
    (exact (Eq.trans (ih (startup-step s e) (And.left step)) (And.right step)))))
