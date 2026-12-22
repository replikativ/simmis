(ns is.simm.room-query
  "Simmis room relations over Dvergr data. Pass rules as the % input to
   Datahike. All rule arguments denote entities in the same snapshot.
   These rules describe data, they do not grant or restrict access.")

(defn post?
  "Classify a Dvergr room envelope by its delivery fields. Mentions and
   model-sharing consent are independent of transcript membership."
  [to recipients]
  (or (contains? #{:team :guide} to) (and (nil? to) (contains? (set recipients) :team))))

(def post-clauses
  "Inline for ordered timeline windows. Bind ?chat to the room entity."
  '[[?m :message/chat ?chat]
    (or [?m :message/to :team]
        [?m :message/to :guide]
        (and [?m :message/recipients :team] (not [?m :message/to _])))
    [?m :message/id ?id]])

(def rules
  "Datahike % input on an authorized room snapshot. Arguments are entity
   IDs, so callers can join or pull any attributes. The timeline uses the
   same clauses inline to preserve bounded, ordered window queries."
  (into [(into '[(post ?m) [?chat :room/slug _]] post-clauses)]
        '[[(reply ?child ?parent)
            (post ?child) (post ?parent)
            [?child :message/chat ?chat] [?parent :message/chat ?chat]
            [?child :message/in-reply-to ?id] [?parent :message/id ?id]]
          [(run-post ?run ?m)
            (post ?m) [?m :message/run-id ?id] [?run :run/id ?id]
            [?run :run/chat ?chat] [?m :message/chat ?chat]]
          [(run-trigger ?run ?m)
            [?run :run/trigger ?id] [?m :message/id ?id]
            [?run :run/chat ?chat] [?m :message/chat ?chat]]
          [(run-trace ?run ?m)
            [?run :run/chat-id ?id] [?trace :chat/id ?id]
            [?m :message/chat ?trace]]
          [(active-agent ?agent)
            [?agent :simmis.assignment/id _]
            [?agent :simmis.assignment/active true]
            [?agent :simmis.assignment/removed false]]
          [(post-author ?post ?agent)
            (post ?post) [?post :message/from ?actor]
            [?agent :simmis.assignment/actor ?actor]]
          [(post-recipient ?post ?agent)
            (post ?post) [?post :message/recipients ?actor]
            [?agent :simmis.assignment/actor ?actor]]
          [(run-child ?parent ?child)
            [?parent :run/id ?id] [?child :run/parent ?id]]
          [(run-dependency ?consumer ?producer)
            [?consumer :run/caused-by ?id] [?producer :run/id ?id]]]))
