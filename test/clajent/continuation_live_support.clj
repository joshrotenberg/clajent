(ns clajent.continuation-live-support
  "Gated Claude close/resume probe: two turns, separate children, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def recall-prompt
  "What was the recall token in my previous message? Reply with only that token. Do not use tools, read or modify files, access the network, or delegate.")
(defn seed-prompt [token]
  (str "Remember this recall token: " token ". Reply with only that token. "
       "Do not use tools, read or modify files, access the network, or delegate."))
(defn options [cwd id]
  (assoc (managed/claude-options cwd id) :no-session-persistence false))

(defn- await-turn! [op timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (turn/next-message! op 0))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond (not= ::waiting r) r
              (>= (System/nanoTime) deadline)
              (throw (ex-info "Continuation wait expired" {:kind :harness-timeout}))
              :else (recur))))))

(defn- one-turn! [settings prompt token timeout trace]
  (let [conn (claude/open! settings) report (atom {}) closed (atom nil)]
    (try
      (let [r (await-turn! (turn/start! conn prompt) timeout)
            expected (or (:session-id settings) (:resume settings))
            observed (get-in r [:session :id])]
        (swap! trace conj r)
        (reset! report {:status (:status r) :token-ok? (= token (str/trim (or (:text r) "")))
                        :session-id observed :turn-index (:turn-index r)
                        :requested-id-matched? (boolean (and (string? observed)
                                                            (.equalsIgnoreCase ^String expected ^String observed)))
                        :event-count (get-in r [:native :event-count])
                        :error (select-keys (:error r) [:kind :reason])}))
      (catch Throwable t
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (reset! report {:status :failed :error (select-keys (ex-data t) [:kind :reason])}))
      (finally
        (claude/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (assoc @report :pid (:pid (claude/snapshot conn))
           :closed-phase (:phase @closed) :child-alive? (:alive? @closed))))

(defn- passed? [r]
  (and (= :completed (:status r)) (:token-ok? r) (:requested-id-matched? r)
       (= :closed (:closed-phase r)) (false? (:child-alive? r))))

(defn exercise! [settings token timeout]
  (managed/require-live!)
  (let [trace (atom [])
        first-turn (one-turn! settings (seed-prompt token) token timeout trace)
        ;; Do not open the resume process until the first result AND cleanup pass.
        second-turn (when (passed? first-turn)
                      (one-turn! (-> settings (dissoc :session-id) (assoc :resume (:session-id settings)))
                                 recall-prompt token timeout trace))
        report {:provider :claude :status (if (and second-turn (passed? second-turn)) :completed :failed)
                :turns (cond-> [first-turn] second-turn (conj second-turn))
                :resume-attempted? (boolean second-turn)
                :distinct-children? (boolean (and second-turn (not= (:pid first-turn) (:pid second-turn))))}]
    (if (= :completed (:status report)) report
        (let [file (io/file "work/live-runs" (str "claude-continuation-" (java.util.UUID/randomUUID) ".edn"))]
          (.mkdirs (.getParentFile file))
          (spit file (pr-str {:report report :trace @trace}))
          (assoc report :diagnostic-file (.getCanonicalPath file))))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-continuation-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) id (str (java.util.UUID/randomUUID))
        token (str "CLAJENT_RECALL_" (java.util.UUID/randomUUID))]
    (try
      (assoc (exercise! (options cwd id) token 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
