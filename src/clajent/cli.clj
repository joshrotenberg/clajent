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
  cj skills [--all] [NAME]  list skills, or print one skill's SKILL.md
  cj run [--all]            list recipes
  cj run NAME [ARGS...]     run a recipe (a main.clj); --help prints its docs
  cj eval 'FORM...'         evaluate Clojure with clajent namespaces aliased
  cj doctor                 check tools on PATH and plugin state
  cj init [--dry-run] [--host claude|codex] [--dir DIR]

Skills and recipes live in skills/ (built-in), ~/.config/cj/skills (user) and
.cj/skills (project). Project beats user beats built-in for the same name;
--all lists every layer's entries with their paths, shadowed ones included.
Agents: start with `cj skills cj`.")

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

(defn- listing [entries]
  (mapv #(select-keys % [:name :description :layer :recipe-layer :doc-layer :mismatch?]) entries))

(defn- all-listing [entries]
  (mapv #(select-keys % [:name :layer :active? :shadowed-by :path]) entries))

(defn- unknown! [kind entry-name]
  (throw (ex-info (str "No " (name kind) " named " (pr-str entry-name))
                  {:kind :not-found :hint (if (= kind :skill) "cj skills" "cj run")})))

(defn dispatch [[command & args]]
  (if (and (#{"skills" "skill" "run"} command) (#{"--help" "-h"} (first args)))
    (println usage)
  (let [entries #(skills/discover (cwd))
        everything #(skills/discover-all (cwd) %)]
    (case command
      (nil "help" "-h" "--help") (println usage)
      "init" (out! (init/init! (parse-init-args args)))
      "doctor" (out! (init/doctor (cwd)))
      ("skills" "skill") (let [found (skills/skills (entries))]
                           (if (= ["--all"] args)
                             (out! (all-listing (everything :skill?)))
                           (if-let [n (first args)]
                             (print (skills/doc-text (or (skills/find-entry found n) (unknown! :skill n))))
                             (out! (listing found)))))
      "run" (let [found (skills/recipes (entries))]
              (if (= ["--all"] args)
                (out! (all-listing (everything :recipe?)))
              (if-let [n (first args)]
                (let [recipe (or (skills/find-entry found n) (unknown! :recipe n))]
                  (if (#{["--help"] ["-h"]} (vec (rest args)))
                    (println (skills/recipe-help recipe))
                    (out! (skills/run-recipe recipe (rest args)))))
                (out! (listing found)))))
      "eval" (out! (eval-forms (str/join " " args)))
      (throw (ex-info (str "Unknown command: " command)
                      (cond-> {:kind :unknown-command :hint "cj help"}
                        (skills/find-entry (skills/recipes (entries)) command)
                        (assoc :hint (str "cj run " command)))))))))

(defn -main [& args]
  (try
    (dispatch args)
    (flush)
    (shutdown-agents)
    (catch Exception e
      (fail! (or (ex-message e) (str (class e))) (ex-data e)))))
