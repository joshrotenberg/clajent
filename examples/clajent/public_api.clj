(ns clajent.public-api
  "Core API tour. Require and -main never launch a provider; -main prints plans.
  Live forms below are separate, explicitly selected caller actions."
  (:require [clajent.claude :as claude]
            [clajent.codex :as codex]
            [clajent.core :as core]
            [clajent.session :as session]
            [clojure.pprint :refer [pprint]]))

(def prompt "Reply exactly FOUR. Do not use tools, read or edit files, access the network, or delegate.")

(defn one-shot-request [provider cwd]
  {:provider provider :cwd cwd :prompt prompt :timeout-ms 120000
   :provider-options (case provider
                       :claude {:tools [] :permission-mode "dontAsk" :max-turns 3}
                       :codex {:sandbox "read-only" :approval-policy "never"})})

(defn native-options [provider cwd]
  (let [request (one-shot-request provider cwd)]
    (merge (dissoc request :provider :provider-options) (:provider-options request))))

(defn opening-request [provider cwd]
  (case provider
    :claude {:provider :claude :cwd cwd
             :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}}
    :codex {:provider :codex :cwd cwd
            :provider-options {:ephemeral true :sandbox "read-only"
                               :approval-policy "never" :approvals-reviewer "user"}
            :initialization {:params {"clientInfo" {"name" "clajent-example" "version" "0.1"}}
                             :timeout-ms 10000}
            :thread-timeout-ms 10000}))

(defn -main
  "Print usage, or both common one-shot and managed opening plans for existing cwd.
  No login, provider turn, process worker, temporary artifact or cleanup side effect."
  [& [cwd]]
  (if cwd
    (pprint
     (into {} (for [provider [:claude :codex]]
                [provider {:native-options (native-options provider cwd)
                           :one-shot-plan (core/plan (one-shot-request provider cwd))
                           :session-plan (session/plan (opening-request provider cwd))}])))
    (println "Plan only: bb -m clajent.public-api /absolute/existing/disposable-git-directory")))

(comment
  (require '[clajent.public-api :as example])
  (def cwd "/absolute/existing/disposable-git-directory")
  (example/-main cwd) ; inspect plans only

  ;; Pick one invocation. These flat option maps preserve native result vocabulary.
  (when (= "1" (System/getenv "CLAJENT_LIVE_TESTS"))
    (claude/query! (example/native-options :claude cwd)))
  (when (= "1" (System/getenv "CLAJENT_LIVE_TESTS"))
    (codex/exec! (example/native-options :codex cwd)))

  ;; Common one-shot lifecycle. Changing provider also changes its native options.
  ;; Retain start!'s handle for later collection/cancel. A synchronous run!/query!/
  ;; exec! wait interruption rethrows and preserves the caller flag; work continues.
  (def run (when (= "1" (System/getenv "CLAJENT_LIVE_TESTS"))
             (core/start! (example/one-shot-request :codex cwd))))
  (core/snapshot run)
  (deref run 100 ::waiting) ; local wait only; raw deref keeps runtime interrupt semantics
  @run
  ;; (core/cancel! run) ; explicit host termination, not native interrupt
  ;; core/run! starts a NEW invocation; it does not collect an existing handle.
  ;; Optional :on-event observes on a separate daemon; callback return/throw does
  ;; not certify native success. After collection, inspect observer loss facts:
  ;; (select-keys (get-in @run [:native :observer])
  ;;              [:overflow-count :discarded-count :in-flight? :closed?])
  ;; Result delivery does not join/revoke an already admitted callback.

  ;; Common managed lifecycle, one selected provider and one turn. Setup failure
  ;; is data; cleanup outcome is separate from the model result. A pending wait
  ;; does not cancel, but this form explicitly closes on leaving the owned scope.
  ;; Interrupted setup returns failed/no handle after bounded cleanup, with caller
  ;; flag restored. Sent setup requests may still have remote effects.
  (when (= "1" (System/getenv "CLAJENT_LIVE_TESTS"))
    (let [opened (session/open! (example/opening-request :claude cwd) 5000)]
      (if (= :opened (:status opened))
        (let [handle (:handle opened)]
          (try
            (let [turn (session/start-turn! handle {:prompt example/prompt})]
              (session/await-turn turn 90000))
            (finally (session/close! handle))))
        opened)))
  ;; Use :codex above for its explicit initialize/thread setup. Existing handles
  ;; can run sequential turns; await the root before admitting another turn.
  ;; Managed await interruption rethrows/preserves caller flag without cancelling.
  ;; Interrupted close wait returns failed cleanup/preserves flag; owned cleanup
  ;; continues. Retain the handle when later closure collection is required.
  ;; Native interrupt is two independent waits, never acknowledgment-as-completion:
  ;; (def control (session/interrupt! active-turn))
  ;; (session/await-control control 10000)
  ;; (session/await-turn active-turn 90000)
  )
