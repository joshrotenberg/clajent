(ns clajent.kernel.ext.examples
  "Example extensions, one of each kind, built only on the kernel's public API.
   Re-evaluate any form from the REPL to change a running kernel."
  (:require
   [clojure.string :as str]
   [clajent.kernel.events :as events]
   [clajent.protocol.model :as model]
   [clajent.kernel.registry :refer [register!]]
   [clajent.kernel.sessions :as sessions]))

;; observer: one line per lifecycle event on the kernel's stderr (stderr so an
;; embedded kernel does not mix into a script's or the CLI's output)
(register! :obs/console
           {:kind :observer
            :on #{:session/created :session/opened :session/turn-started :session/turn-completed
                  :session/closed :session/failed :session/rejected :session/detached
                  :session/approval-requested :session/approval-decided
                  :registry/changed :extension/failed}
            :observe (fn [e]
                       (binding [*out* *err*]
                        (println (format "%6d %-24s %s" (:seq e) (str (:event e))
                                        (str/join " " (keep #(some-> (get e %) pr-str)
                                                            [:session/id :extension/id :reason :result
                                                             :tool :detail :decision :by]))))))})

;; interceptor (routing): sessions created without a :provider alternate claude, codex
(defonce ^:private turn (atom -1))

(register! :routing/round-robin
           {:kind :interceptor
            :point :session/select-provider
            :doc "Alternate claude and codex for requests that name no provider"
            :handler (fn [ctx]
                       (when-not (get-in ctx [:request :provider])
                         (assoc-in ctx [:request :provider] (get [:claude :codex] (mod (swap! turn inc) 2)))))})

;; interceptor (policy): cap concurrently open sessions
(def max-open 4)

(register! :policy/max-open
           {:kind :interceptor
            :point :session/create
            :doc "Refuse a new session when max-open are already open"
            :handler (fn [{:keys [view] :as ctx}]
                       (when (>= (count (filter model/open? (vals (:sessions view)))) max-open)
                         (assoc ctx :veto (str "policy/max-open: " max-open " sessions already open"))))})

;; interceptor (policy): decide tool requests before a person sees them
(def destructive #"rm -rf|git push|sudo |chmod -R")

(register! :policy/guard-destructive
           {:kind :interceptor
            :point :session/permission
            :doc "Deny tool requests that look destructive; leave the rest to a person"
            :handler (fn [{:keys [request] :as ctx}]
                       (when (re-find destructive (str (:detail request)))
                         (assoc ctx :decision :deny :by :policy/guard-destructive
                                :message "Denied by kernel policy: destructive command.")))})

;; command: a new op, bound to a key in the TUI through its :tui metadata
(register! :session/retry
           {:kind :command
            :doc "Send the session's last prompt again"
            :required [:session/id]
            :tui {:key "R" :label "retry" :target :session}
            :handler (fn [{:session/keys [id]} _]
                       (if-let [p (:last-prompt (sessions/session id))]
                         (sessions/prompt! id p)
                         (throw (ex-info "no prompt to retry" {:code :invalid-state :session/id id}))))})

(comment
  ;; From the kernel's nREPL, with the TUI open: change the policy live.
  (register! :policy/max-open
             {:kind :interceptor :point :session/create
              :handler (fn [ctx] (assoc ctx :veto "policy/max-open: frozen from the REPL"))})
  (events/view))
