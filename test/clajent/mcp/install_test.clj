(ns clajent.mcp.install-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.internal.worktree :as worktree]
            [clajent.mcp.install :as install]))

(defn- tmp []
  (.getCanonicalPath (.toFile (java.nio.file.Files/createTempDirectory "kit" (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn- put [dir path text]
  (let [f (io/file dir path)]
    (io/make-parents f)
    (spit f text)))

(defn- text [dir path]
  (let [f (io/file dir path)]
    (when (.exists f) (slurp f))))

(defn- edn-lines
  "A map with one key per line, :a to :f, with changes merged over it."
  [changes]
  (let [m (merge {:a 1 :b 2 :c 3 :d 4 :e 5 :f 6} changes)]
    (str "{" (str/join "\n " (map (fn [k] (str k " " (m k))) [:a :b :c :d :e :f])) "}\n")))

(def ^:private original (edn-lines {}))

(defn- setup
  "A release of bb.edn, agents.edn and a skill, installed once: [from to]."
  []
  (let [from (tmp) to (tmp)]
    (put from "bb.edn" original)
    (put from "agents.edn" original)
    (put from "skills/kit/SKILL.md" "one\ntwo\nthree\n")
    (is (:ok? (install/update! {:from from :to to})))
    [from to]))

(defn- action [result path]
  (:action (first (filter #(= path (:path %)) (:files result)))))

(defn- update-kit [from to]
  (install/update! {:from from :to to}))

(deftest a-first-install-adds-everything
  (let [from (tmp) to (tmp)]
    (put from "bb.edn" original)
    (put from "skills/kit/SKILL.md" "one\n")
    (put from "README.md" "not shipped\n")
    (let [r (update-kit from to)]
      (is (:ok? r))
      (is (= :add (action r "bb.edn")))
      (is (= :add (action r "skills/kit/SKILL.md")))
      (is (= original (text to "bb.edn")))
      (is (nil? (text to "README.md")) "only the kit's paths are installed")
      (is (= original (text to ".kit-install/base/bb.edn"))))
    (testing "running it again changes nothing"
      (let [r (update-kit from to)]
        (is (every? #(= :current (:action %)) (:files r)))
        (is (str/includes? (install/report r) "is current"))))))

(deftest unedited-files-take-the-release
  (let [[from to] (setup)
        new-release (edn-lines {:f 60})]
    (put from "bb.edn" new-release)
    (let [r (update-kit from to)]
      (is (= :replace (action r "bb.edn")))
      (is (= new-release (text to "bb.edn")))
      (is (= new-release (text to ".kit-install/base/bb.edn"))))))

(deftest edits-survive
  (let [[from to] (setup)]
    (testing "an edited file the release did not change is kept"
      (let [mine (edn-lines {:a 10})]
        (put to "bb.edn" mine)
        (let [r (update-kit from to)]
          (is (= :keep (action r "bb.edn")))
          (is (= mine (text to "bb.edn"))))))
    (testing "edits and release changes in different places are merged"
      (put from "bb.edn" (edn-lines {:f 60}))
      (let [r (update-kit from to)]
        (is (:ok? r))
        (is (= :merged (action r "bb.edn")))
        (is (= (edn-lines {:a 10 :f 60}) (text to "bb.edn")))
        (is (= (edn-lines {:f 60}) (text to ".kit-install/base/bb.edn")) "the base is the release, not the merge")
        (is (str/includes? (install/report r) "bb.edn: merged with your changes"))))
    (testing "a later release merges against the last one"
      (put from "bb.edn" (edn-lines {:e 50 :f 60}))
      (is (= :merged (action (update-kit from to) "bb.edn")))
      (is (= (edn-lines {:a 10 :e 50 :f 60}) (text to "bb.edn"))))))

(deftest files-the-kit-does-not-ship-are-left-alone
  (let [[from to] (setup)]
    (put to "skills/mine/SKILL.md" "my skill\n")
    (put to "runs.db" "data")
    (put from "bb.edn" (edn-lines {:f 60}))
    (is (:ok? (update-kit from to)))
    (is (= "my skill\n" (text to "skills/mine/SKILL.md")))
    (is (= "data" (text to "runs.db")))))

(deftest removed-files
  (let [[from to] (setup)]
    (put from "skills/old/SKILL.md" "old\n")
    (put from "skills/edited/SKILL.md" "first\n")
    (update-kit from to)
    (put to "skills/edited/SKILL.md" "edited\n")
    (testing "a file the release dropped goes when unedited, and stays when edited"
      (io/delete-file (io/file from "skills/old/SKILL.md"))
      (io/delete-file (io/file from "skills/edited/SKILL.md"))
      (let [r (update-kit from to)]
        (is (:ok? r))
        (is (= :delete (action r "skills/old/SKILL.md")))
        (is (= :kept-dropped (action r "skills/edited/SKILL.md")))
        (is (nil? (text to "skills/old/SKILL.md")))
        (is (= "edited\n" (text to "skills/edited/SKILL.md")))
        (is (nil? (text to ".kit-install/base/skills/old/SKILL.md")))))
    (testing "a file you removed stays removed"
      (io/delete-file (io/file to "skills/kit/SKILL.md"))
      (put from "skills/kit/SKILL.md" "one\ntwo\nchanged\n")
      (let [r (update-kit from to)]
        (is (= :left-removed (action r "skills/kit/SKILL.md")))
        (is (nil? (text to "skills/kit/SKILL.md")))))))

(defn- conflicted
  "An install where bb.edn conflicts over :c, and agents.edn could update:
  [from to mine release]."
  []
  (let [[from to] (setup)
        mine (edn-lines {:c 30})
        release (edn-lines {:c 300})]
    (put to "bb.edn" mine)
    (put from "bb.edn" release)
    (put from "agents.edn" (edn-lines {:f 60}))
    [from to mine release]))

(deftest a-conflict-changes-nothing-installed
  (let [[from to mine] (conflicted)
        r (update-kit from to)
        merge-text (text to "bb.edn.merge")]
    (is (false? (:ok? r)))
    (is (= :conflict (action r "bb.edn")))
    (is (= mine (text to "bb.edn")))
    (is (= original (text to "agents.edn")) "another file's clean update waits too")
    (is (= original (text to ".kit-install/base/agents.edn")))
    (is (str/includes? merge-text "<<<<<<< installed"))
    (is (str/includes? merge-text ":c 30"))
    (is (str/includes? merge-text ":c 300"))
    (is (str/includes? (install/report r) "nothing was changed"))
    (is (str/includes? (install/report r) "bb.edn: your changes and the release change the same lines"))
    (testing "a .merge file being worked on is not rewritten"
      (put to "bb.edn.merge" "half done")
      (is (false? (:ok? (update-kit from to))))
      (is (= "half done" (text to "bb.edn.merge"))))))

(deftest moving-the-resolved-file-into-place-finishes
  (let [[from to] (conflicted)
        resolved (str/replace (edn-lines {:c 301}) ":d 4" ":c2 30\n :d 4")]
    (update-kit from to)
    (put to "bb.edn" resolved)
    (io/delete-file (io/file to "bb.edn.merge"))
    (let [r (update-kit from to)]
      (is (:ok? r) "a resolution that differs from the release does not conflict again")
      (is (= resolved (text to "bb.edn")))
      (is (= (edn-lines {:f 60}) (text to "agents.edn")) "the rest of the update lands")
      (is (= (edn-lines {:c 300}) (text to ".kit-install/base/bb.edn")))
      (is (empty? (.list (io/file to ".kit-install/pending/")))))
    (testing "and the next release merges against the one resolved"
      (put from "bb.edn" (edn-lines {:a 11 :c 300}))
      (let [r (update-kit from to)]
        (is (:ok? r))
        (is (str/includes? (text to "bb.edn") ":a 11"))
        (is (str/includes? (text to "bb.edn") ":c2 30"))))))

(deftest deleting-the-merge-file-keeps-the-installed-one
  (let [[from to mine] (conflicted)]
    (update-kit from to)
    (io/delete-file (io/file to "bb.edn.merge"))
    (is (:ok? (update-kit from to)))
    (is (= mine (text to "bb.edn")))))

(deftest a-merge-that-breaks-the-file-is-a-conflict
  (let [[from to] (setup)]
    (testing "two clean edits adding the same key leave invalid EDN"
      (put to "bb.edn" (str/replace original ":b 2" ":b 2\n :g 7"))
      (put from "bb.edn" (str/replace original ":f 6" ":f 6\n :g 8"))
      (let [r (update-kit from to)]
        (is (false? (:ok? r)))
        (is (= :invalid-edn (:reason (first (filter :reason (:files r))))))))
    (testing "conflict markers moved into place are caught"
      (let [[from to] (conflicted)]
        (update-kit from to)
        (put to "bb.edn" (text to "bb.edn.merge"))
        (io/delete-file (io/file to "bb.edn.merge"))
        (let [r (update-kit from to)]
          (is (false? (:ok? r)))
          (is (= :conflict-markers (:reason (first (filter :reason (:files r)))))))))))

(defn- git-repo
  "A repository whose bb.edn was each of versions in turn."
  [versions]
  (let [dir (tmp)]
    (worktree/run-git dir "init" "-q")
    (doseq [v versions]
      (put dir "bb.edn" v)
      (worktree/run-git dir "add" "-A")
      (worktree/run-git dir "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "v"))
    dir))

(deftest an-install-with-no-record
  (let [new-release (edn-lines {:f 60})
        from (git-repo [original new-release])]
    (testing "takes the release when it matches a past version"
      (let [to (tmp)]
        (put to "bb.edn" original)
        (let [r (update-kit from to)]
          (is (:ok? r))
          (is (= :replace (action r "bb.edn")))
          (is (= new-release (text to "bb.edn"))))))
    (testing "conflicts when it matches none, and deleting the .merge keeps it"
      (let [to (tmp)
            mine (edn-lines {:a 10})]
        (put to "bb.edn" mine)
        (let [r (update-kit from to)]
          (is (false? (:ok? r)))
          (is (= :no-base (:reason (first (filter :reason (:files r))))))
          (is (= mine (text to "bb.edn"))))
        (io/delete-file (io/file to "bb.edn.merge"))
        (is (:ok? (update-kit from to)))
        (is (= mine (text to "bb.edn")))))))

(deftest refusals
  (let [from (tmp)]
    (put from "bb.edn" original)
    (is (thrown-with-msg? Exception #"from itself" (install/update! {:from from :to from})))
    (is (thrown-with-msg? Exception #"no toolkit files" (install/update! {:from (tmp) :to (tmp)})))))
