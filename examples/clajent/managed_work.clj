(ns clajent.managed-work
  "Text work on an explicitly owned managed session. Requiring or running -main
  only prepares/prints a request; provider activity is a separate caller action."
  (:require [clajent.work :as work]
            [clajent.session :as session]
            [clojure.string :as str]
            [clojure.pprint :refer [pprint]]))

(def literal-work
  {:id :example/literal-reply
   :input-check (fn [input]
                  (when-not (and (map? input) (string? (:expected input))
                                 (not (str/blank? (:expected input)))
                                 (not (str/includes? (:expected input) "\u0000")))
                    {:expected :nonblank-nul-free-string}))
   :prompt (fn [{:keys [expected]}]
             (str "Reply exactly " expected
                  ". Do not use tools, read or modify files, access the network, or delegate."))
   :output {:check (fn [answer] (when-not (and (string? answer) (not (empty? answer)))
                                {:expected :nonempty-text}))}
   :accept (fn [{:keys [input value]}]
             (when-not (= (:expected input) value)
               {:expected (:expected input) :actual value}))})

(def example-input {:expected "FOUR"})

(defn -main
  "Pure runnable preparation example: bb -m clajent.managed-work, or
  clojure -M:repl -m clajent.managed-work. No provider launch or file lookup."
  [& _]
  (pprint (work/prepare-session literal-work example-input {})))

(comment
  ;; Prepare first, then review on a handle you explicitly opened. Claude uses
  ;; {} turn options; Codex may accept {:provider-options {...}} via native checks.
  (def prepared (work/prepare-session literal-work example-input {}))
  (session/turn-plan owned-handle (:request prepared))

  ;; One explicitly selected owned handle, one start, one bounded root wait.
  ;; Evaluate provider activity only with the exact live opt-in. A pending wait
  ;; does not cancel; local rejection does not retry or rewrite native success.
  (when (= "1" (System/getenv "CLAJENT_LIVE_TESTS"))
    (try
      (let [turn (session/start-turn! owned-handle (:request prepared))
            result (session/await-turn turn 90000)]
        {:prepared prepared :result result
         :report (work/check-session literal-work example-input result)})
      (finally (session/close! owned-handle))))
  ;; Opening setup/cleanup waits belong to the caller; see README opening forms.
  ;; Plain result/native identity and local contract report have distinct scopes.
  )
