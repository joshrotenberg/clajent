(ns clajent.internal.tools
  "Portable CLI tool boundary. No BBA configuration, task context or global state."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

(def execution-keys #{:cwd :binary :env :ok-exits})

(defn invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-input))))

(defn text! [value argument]
  (when-not (and (string? value) (not (str/blank? value))
                 (not (str/includes? value "\u0000")))
    (invalid! "Expected nonblank text without NUL" {:argument argument})))

(defn operand! [value argument]
  (text! value argument)
  (when (str/starts-with? value "-")
    (invalid! "An operand cannot start with '-'" {:argument argument})))

(defn options! [options allowed]
  (when-not (and (map? options) (not (record? options))
                 (every? allowed (keys options)))
    (invalid! "Unsupported tool options" {:allowed allowed})))

(defn directory! [cwd]
  (when (nil? cwd)
    (invalid! ":cwd is required: an absolute directory" {:argument :cwd}))
  (text! cwd :cwd)
  (let [file (io/file cwd)]
    (when-not (and (.isAbsolute file) (.isDirectory file))
      (invalid! "cwd must be an absolute existing directory" {:argument :cwd}))
    (.getCanonicalPath file)))

(defn integer! [value minimum maximum argument]
  (when-not (and (integer? value) (<= minimum value maximum))
    (invalid! "Integer is outside the supported range"
              {:argument argument :minimum minimum :maximum maximum})))

(defn run
  "Collect one explicit argv invocation as UTF-8. Inherits the environment;
  :env overlays strings. No shell, retries, timeout or output retention bound.
  Tool commands are synchronous; callers own where/how they schedule them."
  [default-binary args options]
  (options! options execution-keys)
  (let [cwd (directory! (:cwd options))
        binary (get options :binary default-binary)
        ok-exits (get options :ok-exits #{0})]
    (text! binary :binary)
    (when-not (and (vector? args)
                   (every? #(and (string? %) (not (str/includes? % "\u0000"))) args))
      (invalid! "argv must be a vector of strings without NUL" {:argument :args}))
    (when-not (and (set? ok-exits) (seq ok-exits)
                   (every? #(and (integer? %) (<= 0 % 255)) ok-exits))
      (invalid! "ok-exits must be a nonempty set of exit codes" {:argument :ok-exits}))
    (when (contains? options :env)
      (when-not (and (map? (:env options))
                     (every? (fn [[k v]]
                               (and (string? k) (not (str/blank? k))
                                    (not (re-find #"[=\u0000]" k))
                                    (string? v) (not (str/includes? v "\u0000"))))
                             (:env options)))
        (invalid! "env must map environment variable names to strings" {:argument :env})))
    (let [result (apply shell/sh
                        (concat [binary] args [:dir cwd :encoding "UTF-8"]
                                (when (contains? options :env)
                                  [:env (merge (into {} (System/getenv)) (:env options))])))]
      (when-not (contains? ok-exits (:exit result))
        (throw (ex-info (str default-binary " command failed: " (str/trim (:err result)))
                        {:kind :command-failed :command default-binary :argv args :cwd cwd
                         :exit (:exit result) :stdout (:out result) :stderr (:err result)})))
      result)))
