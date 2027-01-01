(ns simmis.model
  "One trusted observer of one interest. A fresh generation fences all
   previously issued packets. Version zero is a valid initial snapshot."
  (:require [ansatz.core :as a]))

(a/load-init!)

(a/structure Interest []
  (epoch Nat) (allowed Bool) (shown Bool) (origin Nat) (basis Nat))

(a/inductive Notice []
  (replace [grant Bool])
  (snapshot [stamp Nat] [version Nat])
  (delta [stamp Nat] [base Nat] [version Nat]))

(a/defn current [s :- Interest, stamp :- Nat] Bool
  (Bool.and (:allowed s) (Nat.beq stamp (:epoch s))))

(a/defn accept [s :- Interest, stamp :- Nat, version :- Nat] Interest
  (if (Bool.and (current s stamp) (Nat.ble (:basis s) version))
    (Interest.mk (:epoch s) (:allowed s) true stamp version)
    s))

(a/defn observe [s :- Interest, e :- Notice] Interest
  (match e
    (replace grant) (Interest.mk (+ (:epoch s) 1) grant false 0 0)
    (snapshot stamp v) (accept s stamp v)
    (delta stamp base v)
    (if (Bool.and (:shown s) (Bool.and (Nat.beq base (:basis s)) (Nat.ble (+ base 1) v)))
      (accept s stamp v)
      s)))

(a/defn valid-view [s :- Interest] Prop
  (=> (= (:shown s) true)
      (And (= (:allowed s) true) (= (Nat.beq (:origin s) (:epoch s)) true))))

(a/defn observe-all [s :- Interest, events :- (List Notice)] Interest
  (match events nil s
         (cons head tail) (observe-all (observe s head) tail)))

;; A dispatch is a live business effect. An experiment can have a separate
;; compute grant. The counter records live admissions along this lineage.
(a/structure Host []
  (generation Nat) (live Bool) (right Bool) (count Nat))

(a/inductive Action []
  (policy [right Bool])
  (fork)
  (dispatch [ticket Nat]))

(a/defn admit [h :- Host, event :- Action] Host
  (match event
    (policy r) (Host.mk (+ (:generation h) 1) (:live h) r (:count h))
    fork (Host.mk (+ (:generation h) 1) false false (:count h))
    (dispatch t)
    (if (Bool.and (:live h) (Bool.and (:right h) (Nat.beq t (:generation h))))
      (Host.mk (:generation h) (:live h) (:right h) (+ (:count h) 1))
      h)))

(a/defn run-host [h :- Host, events :- (List Action)] Host
  (match events nil h
         (cons head tail) (run-host (admit h head) tail)))

;; Restrict Host to ONE durable occurrence. The host key (activation,
;; program revision, source event or intended slot) stays fixed across
;; worker retries. A successful dispatch here admits a root, not an effect.
;; Policy changes must never reset that occurrence's receipt.
(a/defn claim-slot [h :- Host, event :- Action] Host
  (match event
    (policy r) (admit h (Action.policy r))
    fork (admit h Action.fork)
    (dispatch t) (if (Nat.beq (:count h) 0) (admit h (Action.dispatch t)) h)))

(a/defn replay-slot [h :- Host, events :- (List Action)] Host
  (match events nil h
         (cons head tail) (replay-slot (claim-slot h head) tail)))

;; One proposal, and one attempt to accept it. Natural numbers stand for
;; opaque versions of the proposal and states of the Memory. The merge is made
;; aside, on the state `base`. `live` is the state when it would be published.
(a/defn accept-cut [open :- Bool, allowed :- Bool, tip :- Nat, seen :- Nat,
                    base :- Nat, live :- Nat] Bool
  (Bool.and open (Bool.and allowed (Bool.and (Nat.beq tip seen) (Nat.beq base live)))))

;; One pending hire. Stop marks the attempt before a lookup which may
;; find no live Run. The last pre-spawn read occurs after registration.
;; Entry here means deciding to spawn, not dispatch at the provider.
(a/structure Hire []
  (stopped Bool) (registered Bool) (cancelled Bool) (spawn Bool))

(a/inductive Startup []
  (mark)
  (lookup)
  (register)
  (check))

(a/defn startup-step [s :- Hire, e :- Startup] Hire
  (match e
    mark (Hire.mk true (:registered s) (:cancelled s) (:spawn s))
    lookup (Hire.mk (:stopped s) (:registered s) (:registered s) (:spawn s))
    register (Hire.mk (:stopped s) true (:cancelled s) (:spawn s))
    check (if (:registered s)
            (if (:stopped s) (Hire.mk true true true (:spawn s))
              (Hire.mk false true (:cancelled s) true))
            s)))

(a/defn startup-trace [s :- Hire, events :- (List Startup)] Hire
  (match events nil s
         (cons head tail) (startup-trace (startup-step s head) tail)))
