(ns clajent.cli
  "The cj command. Dispatches built-in commands, then skills by name.
  Prints EDN; skill docs print as their SKILL.md text."
  (:require [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def usage
  "cj: Clojure agent toolkit

Usage:
  cj init [--dry-run] [--host claude|codex] [--dir DIR]
  cj doctor
  cj skills                 list skills (built-in, ~/.config/cj/skills, .cj/skills)
  cj skills show NAME       print a skill's SKILL.md
  cj eval 'FORM...'         evaluate Clojure with clajent namespaces aliased
  cj NAME [ARGS...]         run a skill that has a main.clj

Agents: start with `cj skills show cj`.")

(defn- cwd [] (System/getProperty "user.dir"))

(defn- out! [value] (when (some? value) (pprint/pprint value)))

(defn- fail! [message data]
  (binding [*out* *err*] (println "cj:" message) (when (seq data) (pprint/pprint data)))
  (System/exit 1))

(defn- value! [flag more]
  (or (first more) (throw (ex-info (str flag " needs a value") {:kind :invalid-input}))))

(defn parse-init-args [args]
  (loop [args args opts {}]
    (if-let [[a & more] (seq args)]
      (case a
        "--dry-run" (recur more (assoc opts :dry-run? true))
        "--host" (let [h (keyword (value! a more))]
                   (when-not (init/host-fns h)
                     (throw (ex-info (str "Unknown host: " (name h)) {:kind :invalid-input :supported [:claude :codex]})))
                   (recur (rest more) (update opts :hosts (fnil conj #{}) h)))
        "--dir" (recur (rest more) (assoc opts :dir (value! a more)))
        (throw (ex-info (str "Unknown init option: " a) {:kind :invalid-input})))
      opts)))

(def eval-preamble
  '(require '[clajent.git :as git] '[clajent.gh :as gh] '[clajent.core :as agent]
            '[clajent.run :as run] '[clajent.task :as task] '[clajent.work :as work]
            '[clajent.proc :as proc] '[clojure.string :as str] '[clojure.java.io :as io]))

(defn eval-forms
  "Evaluate every form in text in a fresh user namespace with clajent aliases; return the last value."
  [text]
  (binding [*ns* (create-ns 'cj.user)]
    (refer-clojure)
    (eval eval-preamble)
    (let [r (java.io.PushbackReader. (java.io.StringReader. text))]
      (loop [value nil]
        (let [form (read {:eof ::eof} r)]
          (if (= ::eof form) value (recur (eval form))))))))

(defn dispatch [[command & args]]
  (case command
    (nil "help" "-h" "--help") (println usage)
    "init" (out! (init/init! (parse-init-args args)))
    "doctor" (out! (init/doctor (cwd)))
    "skills" (if (= "show" (first args))
               (if-let [s (skills/find-skill (cwd) (second args))]
                 (print (skills/doc-text s))
                 (throw (ex-info (str "No skill named " (pr-str (second args))) {:kind :unknown-skill :hint "cj skills"})))
               (out! (skills/discover (cwd))))
    "eval" (out! (eval-forms (str/join " " args)))
    (if-let [s (skills/find-skill (cwd) command)]
      (if (:runnable? s)
        (out! (skills/run-skill s args))
        (print (skills/doc-text s)))
      (throw (ex-info (str "Unknown command or skill: " command) {:kind :unknown-skill :hint "cj skills"})))))

(defn -main [& args]
  (try
    (dispatch args)
    (flush)
    (shutdown-agents)
    (catch Exception e
      (fail! (or (ex-message e) (str (class e))) (ex-data e)))))
