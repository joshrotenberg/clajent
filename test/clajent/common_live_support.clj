(ns clajent.common-live-support
  "Separately gated common opening/start/wait/snapshot/close smoke: one turn/provider."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-structured-live-support :as structured]
            [clajent.internal.session :as session]
            [clajent.internal.claude-turn :as claude]
            [clajent.internal.codex-turn :as codex]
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
(defn- inspect! [provider trace frame]
  (when frame
    (retain! trace frame)
    (let [raw (:native frame)
          item (get-in frame [:params "item"])
          blocks (concat (get-in raw ["message" "content"]) [(get-in raw ["event" "content_block"])])]
      (when (or (= :request (:type frame)) (= :control-request (:type frame)) (= "control_request" (get raw "type"))
                (and (= provider :codex) (get item "type")
                     (not (#{"agentMessage" "reasoning" "userMessage"} (get item "type"))))
                (some #(= "tool_use" (get % "type")) blocks))
        (throw (ex-info "Common smoke observed action" {:kind :acceptance :reason :unexpected-action}))))))
(defn exercise! [request marker timeout-ms]
  (managed/require-live!)
  (let [provider (:provider request) handle (atom nil) native-turn (atom nil)
        trace (atom []) closed (atom nil)
        report (atom {:provider provider :status :failed :requested request
                      :effective-generation-model :unknown :usage :unknown :cost-usd :unknown})]
    (try
      (let [opened (session/open! request 5000)]
        (retain! trace (dissoc opened :handle))
        (swap! report assoc :opening-status (:status opened) :opening-facts (:opening-facts opened))
        (when-not (= :opened (:status opened)) (throw (ex-info "Common opening failed" {:kind :acceptance :reason :opening})))
        (reset! handle (:handle opened))
        (let [start (case provider :claude claude/start! :codex codex/start!)
              capture (fn [& args] (let [op (apply start args)] (reset! native-turn op) op))
              prompt (str "Reply exactly " marker ". Do not use tools, read or modify files, access the network, or delegate.")
              op (with-redefs [claude/start! (if (= provider :claude) capture claude/start!)
                               codex/start! (if (= provider :codex) capture codex/start!)]
                   ;; Diagnostic capture only; all execution/admission uses common API.
                   (session/start-turn! @handle {:prompt prompt}))
              next-message! (case provider :claude claude/next-message! :codex codex/next-message!)
              deadline (+ (System/nanoTime) (* timeout-ms 1000000))
              result (loop []
                       (dotimes [_ 64] (inspect! provider trace (next-message! @native-turn 0)))
                       (let [r (session/await-turn op 20)]
                         (cond (not= :pending (:status r)) r
                               (>= (System/nanoTime) deadline) (throw (ex-info "Common root wait expired" {:kind :harness-timeout}))
                               :else (recur))))
              _ (dotimes [_ 64] (inspect! provider trace (next-message! @native-turn 0)))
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
                 :snapshot (session/snapshot @handle)
                 :status (if (and (= :completed (:status result)) scoped? marker-ok? (not actions?)) :completed :failed))))
      (catch Throwable t
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when-let [h @handle] (reset! closed (session/close! h)))))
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
