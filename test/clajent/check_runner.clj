(ns clajent.check-runner
  "bb check: the checks to run before pushing. From the repository root it runs
  the library suite on Babashka (bb test) and on the JVM (clojure -Srepro
  -M:test, skipped with --skip-jvm), lints with clj-kondo (through its pod,
  configured in .clj-kondo/config.edn), checks that relative links in tracked
  Markdown resolve, that tracked Markdown, Clojure, EDN and JSON files contain
  no em dash, and that commits in origin/main..HEAD have conventional-commit
  subjects and no attribution trailers. Prints a report as EDN and exits 1 when
  a step failed. Every step runs even when an earlier one fails.

  bb lint [base] runs only the checks that need no test run (clj-kondo, links,
  em dashes, commits), with commits checked in base..HEAD; CI uses it."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(defn- sh [root & args]
  (apply shell/sh (concat args [:dir root])))

(defn- tail [s n]
  (let [lines (str/split-lines (str s))]
    (str/join "\n" (drop (max 0 (- (count lines) n)) lines))))

(defn- tracked [root & pathspecs]
  (let [{:keys [out]} (apply sh root "git" "ls-files" "-z" "--" pathspecs)]
    (vec (remove str/blank? (str/split out #"\u0000")))))

(defn suite
  "Run a test command; pass when it exits 0. Keeps the summary line
  clojure.test prints, and the end of the output when it fails."
  [root command]
  (let [{:keys [exit out err]} (apply sh root command)
        output (str out err)
        counts (last (re-seq #"Ran \d+ tests containing \d+ assertions\." output))]
    (cond-> {:ok? (zero? exit) :command (str/join " " command)}
      counts (assoc :ran counts)
      (not (zero? exit)) (assoc :exit exit :output (tail output 40)))))

(defn broken-links
  "Relative links in tracked Markdown files whose targets do not exist."
  [root]
  (let [files (tracked root "*.md")
        broken (for [file files
                     :let [dir (.getParentFile (io/file root file))
                           text (str/replace (slurp (io/file root file)) #"(?s)```.*?```" "")]
                     [_ target] (re-seq #"\]\(([^)\s]+)\)" text)
                     :let [path (first (str/split target #"#"))]
                     :when (and (not (str/blank? path)) (not (re-find #"^[a-z][a-z0-9+.-]*:" path)))
                     :when (not (.exists (io/file dir path)))]
                 {:file file :target target})]
    (cond-> {:ok? (empty? broken) :checked (count files)}
      (seq broken) (assoc :broken (vec broken)))))

(def ^:private em-dash (str (char 0x2014)))

(defn em-dashes
  "Tracked Markdown, Clojure, EDN and JSON files that contain an em dash."
  [root]
  (let [files (tracked root "*.md" "*.clj" "*.cljc" "*.edn" "*.json")
        found (vec (filter #(str/includes? (slurp (io/file root %)) em-dash) files))]
    (cond-> {:ok? (empty? found) :checked (count files)}
      (seq found) (assoc :found found))))

(def clj-kondo-version
  "The clj-kondo pod lint loads from the Babashka pod registry."
  "2026.08.04")

(def lint-paths ["src" "test" "bb.edn"])

(defn lint
  "clj-kondo over lint-paths, through its pod: passes with no errors and no
  warnings. Info findings are reported but do not fail."
  [root]
  ((requiring-resolve 'babashka.pods/load-pod) 'clj-kondo/clj-kondo clj-kondo-version)
  (let [{:keys [findings summary]}
        ((requiring-resolve 'pod.borkdude.clj-kondo/run!)
         {:lint (mapv #(str (io/file root %)) lint-paths)
          :config-dir (str (io/file root ".clj-kondo"))
          :parallel true})
        shown (fn [f] (str (.relativize (.toPath (io/file root)) (.toPath (io/file (:filename f))))
                           ":" (:row f) " " (name (:type f)) " " (:message f)))
        failing (filter #(#{:error :warning} (:level %)) findings)]
    (cond-> {:ok? (empty? failing)
             :errors (:error summary 0) :warnings (:warning summary 0) :info (:info summary 0)}
      (seq findings) (assoc :findings (mapv shown (take 50 findings))))))

(def ^:private conventional
  #"^(feat|fix|docs|refactor|test|chore|build|perf|ci|style|revert)(\([^)]+\))?!?: \S")

(defn commit-messages
  "Commits in base..HEAD (base defaults to origin/main): conventional subjects,
  and no Co-Authored-By or Generated with lines. Skipped when base does not
  exist."
  ([root] (commit-messages root "origin/main"))
  ([root base]
  (if-not (zero? (:exit (sh root "git" "rev-parse" "--verify" "-q" base)))
    {:ok? true :skipped (str base " does not exist")}
    (let [{:keys [out]} (sh root "git" "log" "--format=%H%x00%s%x00%b%x01" (str base "..HEAD"))
          commits (for [entry (str/split out #"\u0001") :when (not (str/blank? entry))
                        :let [[sha subject body] (str/split (str/triml entry) #"\u0000" 3)]]
                    {:sha (subs sha 0 (min 12 (count sha))) :subject subject :body (str body)})
          bad (for [{:keys [sha subject body]} commits
                    :let [problems (cond-> []
                                     (not (re-find conventional subject)) (conj :subject)
                                     (re-find #"(?mi)^(co-authored-by:|.*generated with)" body) (conj :attribution))]
                    :when (seq problems)]
                {:sha sha :subject subject :problems problems})]
      (cond-> {:ok? (empty? bad) :checked (count commits)}
        (seq bad) (assoc :bad (vec bad)))))))

(defn steps
  "The steps for root as [name f] pairs in run order."
  [root skip-jvm]
  [[:bb-test #(suite root ["bb" "test"])]
   [:jvm-test (if skip-jvm (constantly {:ok? true :skipped "--skip-jvm"}) #(suite root ["clojure" "-Srepro" "-M:test"]))]
   [:lint #(lint root)]
   [:links #(broken-links root)]
   [:em-dashes #(em-dashes root)]
   [:commits #(commit-messages root)]])

(defn lint-steps
  "The steps bb lint runs: everything but the test suites."
  [root base]
  [[:lint #(lint root)]
   [:links #(broken-links root)]
   [:em-dashes #(em-dashes root)]
   [:commits #(commit-messages root base)]])

(defn- run-steps [root steps]
  (let [results (into (array-map) (for [[k f] steps] [k (f)]))]
    {:ok? (every? :ok? (vals results))
     :failed (vec (for [[k r] results :when (not (:ok? r))] k))
     :skipped (vec (for [[k r] results :when (:skipped r)] k))
     :root root
     :steps results}))

(defn report [root skip-jvm]
  (run-steps root (steps root skip-jvm)))

(defn- root []
  (str/trim (:out (shell/sh "git" "rev-parse" "--show-toplevel"))))

(defn- exit! [r]
  (pprint/pprint r)
  (shutdown-agents)
  (System/exit (if (:ok? r) 0 1)))

(defn -main [& args]
  (exit! (report (root) (some #{"--skip-jvm"} args))))

(defn lint-main
  "bb lint [base]: the checks that need no test run, commits in base..HEAD."
  [& [base]]
  (let [r (root)]
    (exit! (run-steps r (lint-steps r (or base "origin/main"))))))
