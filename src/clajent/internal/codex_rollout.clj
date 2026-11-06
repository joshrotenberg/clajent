(ns clajent.internal.codex-rollout
  "What Codex records for a turn in its session rollout and codex exec --json
  does not report. A failed turn's error: exec reports message text only
  ({\"message\" ...}); the rollout's task_complete event for the turn also has
  codex_error_info, the typed cause, such as usage_limit_exceeded. The
  conversation's size: exec's usage sums every model call in the turn; the
  rollout's token_count events have the last call's usage and the model's
  context window. Rollouts are
  HOME/sessions/YYYY/MM/DD/rollout-TIME-THREAD.jsonl, by local date; a hermetic
  turn's generated home links sessions/ to the user's."
  (:require [clajent.internal.strict-json :as strict-json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io RandomAccessFile)
           (java.time Instant ZoneId)))

(def ^:private tail-bytes "How much of the end of a rollout is read." (* 1024 1024))

(def ^:private message-limit "Most characters of the error message kept." 4096)

(defn- v7-millis
  "The creation time in Unix milliseconds of a version 7 UUID, as Codex thread
  ids are, else nil."
  [id]
  (when-let [[_ high low] (re-matches #"(?i)([0-9a-f]{8})-([0-9a-f]{4})-7[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}" id)]
    (Long/parseLong (str high low) 16)))

(defn file
  "The uncompressed rollout of thread id under home, looked for on the local
  date its version 7 id was created and on the dates from the day before
  start-ms to today, the newest by name on a date; or nil."
  [home id start-ms]
  (let [zone (ZoneId/systemDefault)
        date #(.toLocalDate (.atZone (Instant/ofEpochMilli %) zone))
        today (date (System/currentTimeMillis))
        dates (distinct (concat (some-> (v7-millis id) date vector)
                                (take-while #(not (.isAfter ^java.time.LocalDate % today))
                                            (iterate #(.plusDays ^java.time.LocalDate % 1) (.minusDays (date start-ms) 1)))))
        suffix (str "-" id ".jsonl")]
    (some (fn [^java.time.LocalDate d]
            (let [dir (io/file home "sessions" (format "%04d" (.getYear d)) (format "%02d" (.getMonthValue d))
                               (format "%02d" (.getDayOfMonth d)))]
              (some (fn [^java.io.File f]
                      (when (and (str/starts-with? (.getName f) "rollout-") (str/ends-with? (.getName f) suffix) (.isFile f))
                        f))
                    (reverse (sort (.listFiles dir))))))
          dates)))

(defn- tail-lines
  "The complete lines in the last tail-bytes of file, last first."
  [^java.io.File file]
  (with-open [in (RandomAccessFile. file "r")]
    (let [length (.length in)
          start (max 0 (- length tail-bytes))
          buffer (byte-array (- length start))]
      (.seek in start)
      (.readFully in buffer)
      (let [lines (str/split-lines (String. buffer "UTF-8"))]
        (reverse (if (pos? start) (rest lines) lines))))))

(defn- task-complete [line]
  (when (str/includes? line "\"task_complete\"")
    (let [record (try (strict-json/read-document line) (catch Exception _ nil))
          payload (when (map? record) (get record "payload"))]
      (when (and (= "event_msg" (get record "type")) (map? payload) (= "task_complete" (get payload "type")))
        payload))))

(defn turn-error
  "The error of the last task_complete event in the rollout of thread id under
  home, {\"message\" ... \"codex_error_info\" ...} with the message bounded,
  when that turn started no earlier than start-ms (Unix milliseconds) and
  failed; nil otherwise, including when the rollout cannot be found or read."
  [home id start-ms]
  (try
    (when-let [f (and home (string? id) (file home id start-ms))]
      (let [payload (some task-complete (tail-lines f))
            error (get payload "error")
            started (get payload "started_at")]
        (when (and (map? error) (integer? started)
                   ;; started_at is whole seconds.
                   (>= (* 1000 (long started)) (- start-ms 1000)))
          (cond-> (select-keys error ["message" "codex_error_info"])
            (string? (get error "message"))
            (update "message" #(subs % 0 (min (count %) message-limit)))))))
    (catch Exception _ nil)))

(defn- token-count [line]
  (when (str/includes? line "\"token_count\"")
    (let [record (try (strict-json/read-document line) (catch Exception _ nil))
          payload (when (map? record) (get record "payload"))
          info (when (map? payload) (get payload "info"))]
      (when (and (= "event_msg" (get record "type")) (= "token_count" (get payload "type")) (map? info))
        (assoc info "timestamp" (get record "timestamp"))))))

(defn- count? [x] (and (integer? x) (not (neg? x))))

(defn context
  "The conversation's size after the last model call of the turn in the
  rollout of thread id under home: {:tokens n}, with :window when the rollout
  names the model's context window, from the last token_count event, when it
  was recorded no earlier than start-ms (Unix milliseconds); nil otherwise,
  including when the rollout cannot be found or read."
  [home id start-ms]
  (try
    (when-let [f (and home (string? id) (file home id start-ms))]
      (let [info (some token-count (tail-lines f))
            last-usage (get info "last_token_usage")
            at (some-> (get info "timestamp") Instant/parse .toEpochMilli)
            tokens (when (map? last-usage)
                     (let [total (get last-usage "total_tokens")
                           in (get last-usage "input_tokens")
                           out (get last-usage "output_tokens")]
                       (cond (count? total) total
                             (and (count? in) (count? out)) (+ in out))))
            window (get info "model_context_window")]
        (when (and tokens at (>= at (- start-ms 1000)))
          (cond-> {:tokens tokens}
            (and (count? window) (pos? window)) (assoc :window window)))))
    (catch Exception _ nil)))
