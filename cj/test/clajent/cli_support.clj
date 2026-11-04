(ns clajent.cli-support
  "Helpers shared by the cli test namespaces."
  (:require [clajent.cli :as cli]
            [clajent.cli.skills :as skills]
            [clajent.git :as git]
            [clajent.internal.tools :as tools]
            [clajent.tools-test-support :refer [write!]]
            [clojure.data.json :as json]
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

(defn issue-of [prompt]
  (parse-long (second (re-find #"Issue #(\d+):" prompt))))

(def fake-issue-view
  (fn [n _] {"number" n "title" (str "Fix " n) "body" "Body." "comments" []}))

;; A gh double over a bare remote, shared by the ship and prepare-issue tests

(defn url [n] (str "https://github.com/o/r/pull/" n))

(defn remote-head [remote branch]
  (try (git/resolve-commit remote (str "refs/heads/" branch)) (catch Exception _ nil)))

(defn fake-gh
  "A gh double over the bare remote, behind gh/run's own option check (the
  one clajent.internal.tools/run makes). Pull requests are (:prs @state) by
  number, from 12 on, each from :head-repo (default o/r) into :base. A pull
  request's head is its branch on the remote, reported (:lag @state) reads
  late after each push. pr merge moves the remote's main to the head, which
  must include main, unless (:queue? @state), when it leaves the pull request
  open as a merge queue does. pr checks reports the buckets of the first
  of (:ci @state), a vector of bucket vectors, one per read with the last
  repeated (default no checks). pr ready --undo makes a draft. pr list
  rows carry each pull request's actual head on the remote as headRefOid,
  without the lag. pr view also answers number, url and comments, which a
  test sets as [:prs N :comments] in state (default none). Each argv is
  kept under (:calls @state)."
  [remote state events]
  (let [flag (fn [args f] (second (drop-while #(not= f %) args)))
        reported (fn [n]
                   (let [actual (remote-head remote (get-in @state [:prs n :branch]))
                         {:keys [seen left]} (get-in @state [:heads n])
                         left (if (some? left) left (:lag @state 0))]
                     (cond (= actual seen) seen
                           (pos? left) (do (swap! state assoc-in [:heads n] {:seen seen :left (dec left)}) seen)
                           :else (do (swap! state assoc-in [:heads n] {:seen actual}) actual))))
        out (fn [x] {:exit 0 :out (json/write-str x) :err ""})
        done {:exit 0 :out "" :err ""}]
    (fn [args options]
      (tools/options! options tools/execution-keys)
      (tools/directory! (:cwd options))
      (swap! state update :calls (fnil conj []) args)
      (let [[cmd sub item] args
            n (some-> item parse-long)
            fields (some-> (flag args "--json") (str/split #","))]
        (swap! events conj (keyword (str cmd "-" sub (when (= "view" sub) (str "-" (str/join "+" fields))))))
        (case [cmd sub]
          ["pr" "list"] (let [b (flag args "--head")]
                          (out (vec (for [[n p] (sort (:prs @state))
                                          :when (and (= b (:branch p)) (= "OPEN" (:state p)))]
                                      {"number" n "url" (url n) "headRefName" b "isDraft" (:draft? p)
                                       "headRefOid" (remote-head remote b)
                                       "baseRefName" (:base p "main")
                                       "headRepository" {"nameWithOwner" (:head-repo p "o/r")}}))))
          ["pr" "create"] (let [n (+ 12 (count (:prs @state)))]
                            (swap! state assoc-in [:prs n] {:branch (flag args "--head") :base (flag args "--base")
                                                            :title (flag args "--title") :body (flag args "--body")
                                                            :draft? true :state "OPEN"})
                            {:exit 0 :out (str "Creating pull request\n" (url n) "\n") :err ""})
          ["pr" "view"] (let [p (get-in @state [:prs n])]
                          (out (into {} (for [f fields]
                                          [f (case f
                                               "headRefOid" (reported n)
                                               "number" n
                                               "url" (url n)
                                               "comments" (:comments p [])
                                               "state" (:state p)
                                               "body" (:body p)
                                               "isDraft" (:draft? p))]))))
          ["pr" "edit"] (do (swap! state assoc-in [:prs n :body] (flag args "--body")) done)
          ["pr" "ready"] (do (swap! state assoc-in [:prs n :draft?] (boolean (some #{"--undo"} args))) done)
          ["pr" "checks"] (let [[now & more] (or (seq (:ci @state)) [[]])]
                            (when more (swap! state assoc :ci (vec more)))
                            (out (vec (for [b now] {"name" (str b "-check") "state" (str/upper-case b) "bucket" b}))))
          ["pr" "merge"] (let [sha (flag args "--match-head-commit")]
                           (when-not (= sha (remote-head remote (get-in @state [:prs n :branch])))
                             (throw (ex-info "The head moved" {:kind :command-failed})))
                           (if (:queue? @state)
                             (swap! state update :queued (fnil conj []) n)
                             (do (git/git remote "merge-base" "--is-ancestor" "refs/heads/main" sha)
                                 (git/git remote "update-ref" "refs/heads/main" sha)
                                 (swap! state #(-> % (assoc-in [:prs n :state] "MERGED")
                                                   (update :merged (fnil conj []) [n (nth args 3)])))))
                           done)
          (throw (ex-info (str "Unexpected gh call " (pr-str args)) {:args args})))))))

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
