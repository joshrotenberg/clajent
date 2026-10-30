(ns clajent.cli-support
  "Helpers shared by the cli test namespaces."
  (:require [clajent.cli :as cli]
            [clajent.cli.skills :as skills]
            [clajent.git]
            [clajent.tools-test-support :refer [write!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn skill! [root skill-name description]
  (write! root (str "skills/" skill-name "/SKILL.md")
          (str "---\nname: " skill-name "\ndescription: " description "\n---\n\n# " skill-name "\n")))

(defn recipe! [root recipe-name source]
  (write! root (str "recipes/" recipe-name ".clj") source))

(defn recipe-entry [dir recipe-name]
  (skills/find-entry (skills/winners (skills/all-entries :recipes [[:project (io/file dir)]])) recipe-name))

(defn in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(defn cj!
  "Run cj with argument strings in dir through clajent.cli/dispatch. Returns
  {:out :err :status} with what it printed; exceptions propagate."
  [dir & args]
  (let [err (java.io.StringWriter.)
        status (atom nil)
        out (binding [*err* err]
              (with-out-str (reset! status (in-dir dir #(cli/dispatch args)))))]
    {:out out :err (str err) :status @status}))

(defn run-id
  "The durable run id cj printed first on stderr err."
  [err]
  (second (re-find #"^cj: durable run (\S+)\n" err)))

(defn cut-journal!
  "Keep the durable journal file only up to its first record that matches
  pred, as a host killed right after writing that record leaves it."
  [file pred]
  (let [lines (str/split-lines (slurp file))
        n (count (take-while #(not (pred (edn/read-string %))) lines))]
    (spit file (str (str/join "\n" (take (inc n) lines)) "\n"))))

(defn issues-repo!
  "A git repository at dir/repo with one commit; returns its path."
  [dir]
  (let [repo (str dir "/repo")
        g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                  "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)]
    (write! repo "a.txt" "a")
    (g "init" "-q" "--initial-branch=main")
    (g "add" "a.txt")
    (g "commit" "-q" "-m" "init")
    repo))

(defn issue-of [prompt]
  (parse-long (second (re-find #"Issue #(\d+):" prompt))))

(def fake-issue-view
  (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body." "comments" []}))

;; The provider double writes these into its working directory on every run.
(def double-files "fixture.json\npid\nseen.json\nready\nartifact-info.json\n")

(defn bbin-launcher [root]
  (str "#!/usr/bin/env bb\n\n; :bbin/start\n;\n; {:coords {:bbin/url \"file://" root "\"}}\n;\n; :bbin/end\n\n"
       "(def script-root " (pr-str root) ")\n"
       "(def tmp-edn (doto (fs/file (fs/temp-dir) (str (gensym \"bbin\")))))\n"))

(defn bbin-git-launcher [root]
  (str "#!/usr/bin/env bb\n\n; :bbin/start\n;\n"
       "; {:coords {:git/url \"https://github.com/joshrotenberg/clajent.git\", :git/sha \"d0ebda6\"},\n"
       ";  :lib io.github.joshrotenberg/clajent}\n;\n; :bbin/end\n\n"
       "(require '[babashka.process :as process]\n         '[babashka.fs :as fs]\n         '[clojure.string :as str])\n\n"
       "(def script-root " (pr-str root) ")\n"
       "(def script-lib 'io.github.joshrotenberg/clajent)\n"
       "(def script-coords {:git/url \"https://github.com/joshrotenberg/clajent.git\", :git/sha \"d0ebda6\"})\n"
       "(def script-main-opts [\"-m\" \"clajent.cli\"])\n"))
