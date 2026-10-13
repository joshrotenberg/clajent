(ns clajent.common-live-support
  "Separately gated common opening/start/wait/snapshot/close smoke: one turn/provider."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-structured-live-support :as structured]
            [clajent.internal.session :as session]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files) (java.nio.file.attribute FileAttribute)))

(defn opening-request [provider cwd]
  (case provider
    :claude {:provider :claude :cwd cwd
             :provider-options (dissoc (managed/claude-options cwd (str (java.util.UUID/randomUUID))) :binary :cwd)}
    :codex {:provider :codex :cwd cwd
            :provider-options (dissoc (structured/thread-options cwd) :cwd)
            :initialization {:params managed/client :timeout-ms 10000} :thread-timeout-ms 10000}))
(defn- retain! [trace value]
  (when (>= (count @trace) 2048) (throw (ex-info "Common smoke trace limit" {:kind :capacity :reason :trace-limit})))
  (swap! trace conj value))
(defn- inspect! [provider trace observation]
  (case (:status observation)
    :empty nil
    :observed
    (let [frame (get-in observation [:native :frame])
          raw (:native frame)
          item (get-in frame [:params "item"])
          blocks (concat (get-in raw ["message" "content"]) [(get-in raw ["event" "content_block"])])]
      (retain! trace {:observation (dissoc observation :native) :native-frame frame})
      (when (or (= :request (:type frame)) (= :control-request (:type frame)) (= "control_request" (get raw "type"))
                (and (= provider :codex) (get item "type")
                     (not (#{"agentMessage" "reasoning" "userMessage"} (get item "type"))))
                (some #(= "tool_use" (get % "type")) blocks))
        (throw (ex-info "Common smoke observed action" {:kind :acceptance :reason :unexpected-action}))))
    (throw (ex-info "Invalid common observation outcome" {:kind :acceptance :reason :observation-outcome}))))
(defn- drain! [provider trace turn]
  ;; Bounded batch; empty ends this local drain, not the root wait or future evidence.
  (loop [remaining 64]
    (when (pos? remaining)
      (let [observation (session/next-observation! turn 0)]
        (inspect! provider trace observation)
        (when (= :observed (:status observation)) (recur (dec remaining)))))))
(defn exercise! [request marker timeout-ms]
  (managed/require-live!)
  (let [provider (:provider request) handle (atom nil) active (atom nil)
        trace (atom []) closed (atom nil)
        report (atom {:provider provider :status :failed :requested request
                      :effective-generation-model :unknown :usage :unknown :cost-usd :unknown})]
    (try
      (let [opened (session/open! request 5000)]
        (retain! trace (dissoc opened :handle))
        (swap! report assoc :opening-status (:status opened) :opening-facts (:opening-facts opened))
        (when-not (= :opened (:status opened)) (throw (ex-info "Common opening failed" {:kind :acceptance :reason :opening})))
        (reset! handle (:handle opened))
        (let [prompt (str "Reply exactly " marker ". Do not use tools, read or modify files, access the network, or delegate.")
              op (session/start-turn! @handle {:prompt prompt})
              _ (reset! active op)
              deadline (+ (System/nanoTime) (* timeout-ms 1000000))
              result (loop []
                       (drain! provider trace op)
                       (let [r (session/await-turn op 20)]
                         (cond (not= :pending (:status r)) r
                               (>= (System/nanoTime) deadline) (throw (ex-info "Common root wait expired" {:kind :harness-timeout}))
                               :else (recur))))
              _ (drain! provider trace op)
              raw @(get-in (session/turn-signals op) [:native :result])
              terminal (get-in raw [:native :terminal])
              _ (retain! trace {:common-result result :native-result raw})
              scoped? (and (= (get-in opened [:opening-facts :connection :connection-id])
                             (get-in result [:identity :observed :connection-id]))
                           (= (get-in result [:identity :observed :id])
                              (case provider :claude (get-in raw [:session :id]) :codex (get-in raw [:thread :id])))
                           (case provider
                             :claude (and (= "success" (get terminal "subtype")) (false? (get terminal "is_error"))
                                          (= (:turn-index raw) (get-in result [:identity :local-turn-index])))
                             :codex (and (= "completed" (get terminal "status"))
                                         (= (:turn-id raw) (get-in result [:identity :native-turn-id :id])))))
              actions? (when (= provider :codex)
                         (some #(not (#{"agentMessage" "reasoning" "userMessage"} (get % "type"))) (get terminal "items")))
              marker-ok? (= marker (str/trim (or (:answer result) "")))]
          (swap! report assoc :terminal-status (:status result) :identity (:identity result)
                 :marker-ok? marker-ok? :terminal-scoped? (boolean scoped?) :no-observed-actions? (not actions?)
                 :error (:error result) :snapshot (session/snapshot @handle)
                 :turn-snapshot (session/turn-snapshot op)
                 :status (if (and (= :completed (:status result)) scoped? marker-ok? (not actions?)) :completed :failed))))
      (catch Throwable t
        (swap! trace conj {:exception (.getName (class t)) :data (select-keys (ex-data t) [:kind :reason])})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when-let [h @handle] (reset! closed (session/close! h)))))
    (when (and (= :failed (:status @report)) @active (not (some :native-result @trace)))
      (let [root (get-in (session/turn-signals @active) [:native :result])]
        (swap! trace conj (if (realized? root) {:available-native-result @root}
                             {:native-result-status :pending}))))
    (let [r (assoc @report :cleanup @closed)
          r (if (and (= :closed (:status @closed)) (false? (get-in @closed [:connection :alive?]))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "common-" (name provider) "-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))
(defn run-smoke! [provider]
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-common-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) marker (str "CLAJENT_COMMON_" (java.util.UUID/randomUUID))]
    (try
      (let [r (exercise! (opening-request provider cwd) marker 90000)
            files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) []))]
        (cond-> (assoc r :unexpected-files files) (seq files) (assoc :status :failed)))
      (finally (live/delete-tree! dir)))))
