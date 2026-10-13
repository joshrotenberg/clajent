(ns clajent.codex-interrupt-live-support
  "Gated owned app-server interrupt/settlement/reuse probe: two turn starts, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn exercise! [options settings timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) report (atom {:provider :codex :status :failed})
        trace (atom []) active-op (atom nil) closed (atom nil)]
    (try
      (let [init (connection/initialize! conn managed/client (min timeout 10000))
            created (waits/await! (:result (thread/start! conn settings)) (min timeout 10000))]
        (swap! trace into [init created])
        (when-not (= :created (:status created))
          (throw (ex-info "Codex thread creation failed" (or (:error created) {:kind :protocol}))))
        (let [ref (:thread created) op (turn/start! conn ref waits/generation-prompt)
              _ (reset! active-op op)
              started (waits/await! (:started op) (min timeout 10000))]
          (swap! trace conj started)
          (swap! report assoc :initialized? (= :ok (:status init))
                 :thread-id (:id ref) :turn-id (:turn-id started) :started-status (:status started))
          (let [active (waits/await-active! op timeout)
                _ (swap! trace conj active)
                _ (swap! report assoc :partial-observed? true)
                control (turn/interrupt! conn op)
                written (waits/await! (:written control) (min timeout 10000))
                ack (waits/await! (:result control) (min timeout 10000))]
            (swap! trace into [written ack])
            (swap! report assoc :control-written-status (:status written)
                   :control-status (:status ack) :request-id (:request-id ack)
                   :control-target-matched? (= (:turn-id active) (:turn-id ack)))
            (when-not (and (= :written (:status written)) (= :acknowledged (:status ack))
                           (= (:turn-id active) (:turn-id ack)))
              (throw (ex-info "Codex interrupt was not acknowledged" (or (:error ack) {:kind :protocol}))))
            ;; Acknowledgment alone is not an interrupted root terminal or safe reuse.
            (let [terminal (managed/await-turn! op turn/next-message! timeout)
                  scoped? (and (= (:id ref) (get-in terminal [:thread :id]))
                               (= (:turn-id active) (:turn-id terminal)))]
              (swap! trace conj terminal)
              (swap! report assoc :terminal-status (:status terminal)
                     :terminal-native-status (get-in terminal [:native :terminal "status"])
                     :terminal-scoped? scoped?)
              (when-not (and (= :interrupted (:status terminal)) scoped?
                             (= "interrupted" (get-in terminal [:native :terminal "status"])))
                (throw (ex-info "No matching native interrupted terminal" {:kind :acceptance :reason :interrupt-terminal})))
              (let [reused (managed/await-turn! (turn/start! conn ref managed/prompt) turn/next-message! timeout)
                    marker-ok? (= managed/marker (str/trim (or (:text reused) "")))
                    same-thread? (= (:id ref) (get-in reused [:thread :id]))
                    distinct-turn? (and (seq (:turn-id reused)) (not= (:turn-id active) (:turn-id reused)))]
                (swap! trace conj reused)
                (swap! report assoc :reuse-status (:status reused) :reuse-marker-ok? marker-ok?
                       :reuse-thread-matched? same-thread? :reuse-distinct-turn? (boolean distinct-turn?)
                       :reuse-turn-id (:turn-id reused)
                       :status (if (and (= :completed (:status reused)) marker-ok? same-thread? distinct-turn?)
                                 :completed :failed)))))))
      (catch Throwable t
        (when-let [op @active-op]
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))]
      (if (and (= :completed (:status r)) (= :closed (:closed-phase r)) (false? (:child-alive? r))) r
          (let [file (io/file "work/live-runs" (str "codex-interrupt-" (java.util.UUID/randomUUID) ".edn"))]
            (.mkdirs (.getParentFile file))
            (spit file (pr-str {:report r :trace @trace :closed @closed}))
            (assoc r :status :failed :diagnostic-file (.getCanonicalPath file)))))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-interrupt-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (managed/thread-options cwd) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
