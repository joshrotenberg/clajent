(ns lab.turn-context
  "Read-only lookup by project and turn identity. Paths come only from saved server state."
  (:require [clojure.java.io :as io]
            [lab.context-snapshot :as snapshot]
            [lab.dashboard :as dashboard])
  (:import (java.io FileNotFoundException)
           (java.nio.file Files LinkOption NoSuchFileException)))

(defn inspect
  [state artifact-dir project-id turn-id]
  (if-let [turn (some #(when (= turn-id (:id %)) %) (:turns (dashboard/project-by-id state project-id)))]
    (if-let [reference (:context-snapshot turn)]
      (try
        (when-not (and (string? (:path reference)) (string? (:cycle-id turn))
                       (re-matches #"[A-Za-z0-9_-]+" (:cycle-id turn))
                       (= (:cycle-id turn) (:cycle-id reference)))
          (throw (ex-info "Invalid saved context reference." {:reason :invalid-reference})))
        (let [options (make-array LinkOption 0)
              root (.toRealPath (.toPath (io/file artifact-dir)) options)
              file (.toRealPath (.toPath (io/file (:path reference))) options)]
          (when-not (and (= (.getParent file) (.resolve root ^String (:cycle-id turn)))
                         (Files/isRegularFile file options))
            (throw (ex-info "Context is outside this project's artifact store." {:reason :outside-root})))
          {:status :available
           :reference (select-keys reference [:cycle-id :created-at :bytes :sha256 :provenance])
           :text (snapshot/read-text (assoc reference :path (str file)))})
        (catch NoSuchFileException _
          {:status :missing :message "The saved context file is missing. No replacement was reconstructed."})
        (catch FileNotFoundException _
          {:status :missing :message "The saved context file is missing or cannot be opened. No replacement was reconstructed."})
        (catch clojure.lang.ExceptionInfo error
          (if (= :mismatch (:reason (ex-data error)))
            {:status :mismatch :message "The saved context file does not match its recorded size or hash. Its contents are not shown."}
            {:status :unavailable :message "The saved context reference is invalid or outside the artifact store."}))
        (catch Exception _
          {:status :unavailable :message "The saved context file could not be read."}))
      {:status :not-recorded :message "No context was recorded for this turn. The current preview cannot tell us what this turn received."})
    {:status :not-found :message "This turn is no longer available in the project's retained history."}))
