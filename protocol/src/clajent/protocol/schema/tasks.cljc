(ns clajent.protocol.schema.tasks
  "The :task/* event contract, as malli schemas. Loading it registers them
   with clajent.protocol.schema, which closes the :task namespace.

   The kernel side (clajent.kernel.ext.tasks) and the tests require it.
   Clients do not: they fold task events with clajent.protocol.tasks, which
   needs no deps, so a client loads without malli."
  (:require
   [clajent.protocol.schema :as schema]
   [clajent.protocol.tasks :as tasks]))

(def task-id [:string {:min 1}])
(def request-id [:or :string :int])

(schema/register-events!
 {:task/created [:map [:task/id task-id] [:title :string] [:spec :map]]
  :task/started [:map [:task/id task-id] [:session/id :string]]
  :task/attempt-started [:map [:task/id task-id] [:attempt pos-int?] [:turn/id :string] [:prompt :string]]
  :task/attempt-finished [:map [:task/id task-id] [:attempt pos-int?]
                          [:turn [:map [:status :keyword] [:answer [:maybe :string]] [:error [:maybe :string]]]]]
  :task/check-finished [:map [:task/id task-id] [:attempt pos-int?]
                        [:check [:map [:status :keyword] [:exit-code [:maybe :int]]
                                 [:duration-ms :int] [:output :string]]]]
  :task/needs-input [:map [:task/id task-id] [:request-id request-id] [:turn/id :string]
                     [:tool [:maybe :string]] [:detail :string] [:deadline :int]]
  :task/approval [:map [:task/id task-id] [:request-id request-id] [:tool [:maybe :string]]
                  [:detail :string] [:decision [:enum :allow :deny]] [:by [:maybe :string]]]
  :task/finished [:map [:task/id task-id] [:status (into [:enum] tasks/finished-statuses)]
                  [:reason [:maybe :string]]]
  :task/resumed [:map [:task/id task-id] [:prompt :string]]
  :task/changes [:map [:task/id task-id]
                 [:changes [:map [:commits [:vector [:map [:sha :string] [:subject :string]]]]
                            [:diff-stat :string] [:files [:vector :string]]
                            [:untracked [:vector :string]] [:dirty :boolean]]]]
  :task/cleaned-up [:map [:task/id task-id] [:removed {:optional true} [:maybe :string]]]})
