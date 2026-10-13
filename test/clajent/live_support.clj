(ns clajent.live-support
  "Opt-in one-shot provider smoke harness; never called by the default suite."
  (:require [clajent.core :as core]
            [clojure.java.io :as io])
  (:import (java.nio.file Files LinkOption)
           (java.nio.file.attribute FileAttribute)))

(def marker {"marker" "clajent-live"})
(def schema {"type" "object" "properties" {"marker" {"type" "string" "enum" ["clajent-live"]}}
             "required" ["marker"] "additionalProperties" false})
(def prompt "Return the structured object {\"marker\":\"clajent-live\"}. Do not use tools, read or modify files, access the network, or delegate.")
(defn enabled? [value] (= "1" value))
(defn live-enabled? [] (enabled? (System/getenv "CLAJENT_LIVE_TESTS")))

(defn providers [args]
  (case (vec args)
    [] #{:claude :codex}
    ["claude"] #{:claude}
    ["codex"] #{:codex}
    (throw (ex-info "Expected no arguments, claude, or codex" {:kind :invalid-input}))))

(defn delete-tree! [file]
  ;; A native fixture may create symlinks; never traverse them during cleanup.
  (when (Files/isDirectory (.toPath ^java.io.File file)
                          (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (doseq [child (or (.listFiles ^java.io.File file) [])] (delete-tree! child)))
  (Files/deleteIfExists (.toPath ^java.io.File file)))

(defn request [provider cwd]
  (merge {:provider provider :cwd cwd :prompt prompt :output-schema schema :timeout-ms 90000}
         (case provider
           :claude {:model (or (System/getenv "CLAJENT_LIVE_CLAUDE_MODEL") "haiku")
                    :provider-options {:tools [] :permission-mode "dontAsk" :safe-mode true
                                       :strict-mcp-config true :max-turns 3 :max-budget-usd 1.0
                                       :no-session-persistence true}}
           :codex (cond-> {:provider-options {:sandbox "read-only" :approval-policy "never"
                                             :skip-git-repo-check true :ephemeral true
                                             :web-search "disabled" :reasoning-effort "low"
                                             :disabled-features ["multi_agent"]}}
                    (System/getenv "CLAJENT_LIVE_CODEX_MODEL")
                    (assoc :model (System/getenv "CLAJENT_LIVE_CODEX_MODEL"))))))

(defn run-smoke!
  "Requires exact live opt-in even when called directly. One fresh turn, no retry.
  Return curated local evidence; never expose raw stderr, auth or full event data."
  [provider]
  (when-not (live-enabled?)
    (throw (ex-info "Live tests require CLAJENT_LIVE_TESTS=1" {:kind :live-tests-disabled})))
  (let [dir (.toFile (Files/createTempDirectory "clajent-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) events (atom 0) handle (atom nil)]
    (try
      (let [op (core/start! (request provider cwd) {:on-event (fn [_] (swap! events inc))})
            _ (reset! handle op)
            result (deref op 95000 ::waiting)
            view (core/snapshot op)
            diagnostic (when (not= :completed (:status result))
                         (let [folder (io/file "work/live-runs")
                               file (io/file folder (str (name provider) "-" (java.util.UUID/randomUUID) ".edn"))]
                           (.mkdirs folder)
                           (spit file (pr-str {:error (:error result) :native (:native result)}))
                           (.getCanonicalPath file)))]
        (if (= ::waiting result)
          (do (core/cancel! op)
              (deref op 5000 nil)
              {:provider provider :status :harness-timeout :marker-ok? false})
          {:provider provider :status (:status result)
           :marker-ok? (= marker (:data result))
           :session-observed? (boolean (seq (get-in result [:session :id])))
           :exit-code (get-in result [:native :exit-code])
           :child-alive? (get-in view [:process :alive?])
           :events-observed @events :duration-ms (:duration-ms result)
           :usage (:usage result) :cost-usd (:cost-usd result)
           :error (select-keys (:error result) [:kind :reason :provider-exit-code])
           :diagnostic-file diagnostic
           :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) []))}))
      (finally
        (when-let [op @handle] (core/cancel! op) (deref op 5000 nil))
        (delete-tree! dir)))))
