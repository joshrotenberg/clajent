(ns lab.code-candidate-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [lab.code-candidate :as candidate])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn git [cwd & args]
  (let [{:keys [exit out err]} (apply shell/sh "git" "-c" "core.hooksPath=/dev/null" "-C" (str cwd)
                                              (concat args [:env (assoc (into {} (System/getenv)) "GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_NOSYSTEM" "1")]))]
    (assert (zero? exit) err) (str/trim out)))
(defn write! [dir path body]
  (let [f (io/file dir path)] (io/make-parents f) (spit f body)))
(defn delete-tree! [file]
  (when (and (.isDirectory file) (not (Files/isSymbolicLink (.toPath file))))
    (doseq [child (.listFiles file)] (delete-tree! child)))
  (Files/deleteIfExists (.toPath file)))
(defn fixture [f]
  (let [root (.toFile (Files/createTempDirectory "clajent-candidate-test-" (make-array FileAttribute 0)))
        repo (io/file root "repo") dir (io/file root "candidate")]
    (try
      (.mkdir repo)
      (git repo "init" "-q")
      (git repo "config" "user.name" "Fixture")
      (git repo "config" "user.email" "fixture@example.invalid")
      (git repo "config" "commit.gpgsign" "false")
      (write! repo ".gitignore" "cache/\n")
      (write! repo "src/a.clj" "old\n")
      (write! repo "src/delete.clj" "delete me\n")
      (write! repo "outside.txt" "untouched\n")
      (git repo "add" ".") (git repo "commit" "-qm" "fixture base")
      (f {:repo repo :dir dir :base (git repo "rev-parse" "HEAD")
          :task {:repository (.getCanonicalPath repo) :directory (.getCanonicalPath dir)
                 :base (git repo "rev-parse" "HEAD") :provider :codex :allowed-paths ["src/"]
                 :acceptance "A bounded fixture change" :checks [:library/jvm-test]}})
      (finally (delete-tree! root)))))
(defn reason [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest preparation-is-pinned-and-never-overwrites
  (fixture
   (fn [{:keys [repo dir base task]}]
     (let [c (candidate/prepare! task)]
       (is (= base (git dir "rev-parse" "HEAD")))
       (is (= "" (git dir "branch" "--show-current"))))
     (is (= :unchanged (:status (candidate/capture! (candidate/prepare! (assoc task :directory (str dir "-other")))))))
     (is (= :invalid-directory (reason #(candidate/prepare! task))))
     (is (= "" (git repo "status" "--porcelain"))))))

(deftest capture-includes-real-paths-and-does-not-change-index-or-source
  (fixture
   (fn [{:keys [repo dir base task]}]
     (let [c (candidate/prepare! task)]
       (write! dir "src/a.clj" "staged\n") (git dir "add" "src/a.clj")
       (write! dir "src/a.clj" "final unstaged\n")
       (Files/delete (.toPath (io/file dir "src/delete.clj")))
       (write! dir "src/new file.clj" "new\n")
       (write! dir "src/line\nbreak.clj" "newline path\n")
       (write! dir "cache/output" "ignored output\n")
       (let [index-before (git dir "write-tree") receipt (candidate/capture! c)]
         (is (= :captured (:status receipt)))
         (is (= #{"src/a.clj" "src/delete.clj" "src/new file.clj" "src/line\nbreak.clj"} (set (:changed-paths receipt))))
         (is (= ["cache/output"] (:ignored-paths receipt)))
         (is (= base (:base receipt)))
         (is (= index-before (git dir "write-tree")))
         (is (= "final unstaged" (git dir "show" (str (:tree receipt) ":src/a.clj"))))
         (is (= "old" (git repo "show" "HEAD:src/a.clj")))
         (is (= "" (git repo "status" "--porcelain")))
         (is (= receipt (candidate/capture! c)))
         (write! dir "src/a.clj" "later\n")
         (let [later (candidate/capture! c)]
           (is (not= (:tree receipt) (:tree later)))
           (is (not= (:diff-sha256 receipt) (:diff-sha256 later)))))))))

(deftest exact-path-scope-sees-deletions-and-directory-prefix-boundaries
  (fixture
   (fn [{:keys [dir task]}]
     (let [c (candidate/prepare! (assoc task :allowed-paths ["src/a.clj"]))]
       (write! dir "src/a.clj" "allowed\n")
       (write! dir "src/a.clj.bak" "not allowed\n")
       (write! dir "src-else/new" "not a src child\n")
       (Files/delete (.toPath (io/file dir "outside.txt")))
       (let [receipt (candidate/capture! c)]
         (is (= :outside-scope (:status receipt)))
         (is (= #{"outside.txt" "src/a.clj.bak" "src-else/new"} (set (:outside-scope receipt))))
         (is (= #{"outside.txt" "src-else/new"}
                (set (:outside-scope (candidate/capture! (assoc-in c [:task :allowed-paths] ["src/"])))))))))))

(deftest preflight-rejects-unpinned-and-invalid-path-tasks-without-a-worktree
  (fixture
   (fn [{:keys [repo dir task]}]
     (doseq [bad [(assoc task :base "main") (assoc task :checks [:shell/anything])
                  (assoc task :allowed-paths ["../"]) (assoc task :allowed-paths ["/src"])
                  (assoc task :allowed-paths ["src//"]) (assoc task :allowed-paths [".git/"])
                  (assoc task :allowed-paths ["src/./a"]) (assoc task :provider :unknown)]]
       (is (= :invalid-task (reason #(candidate/prepare! bad)))))
     (is (not (.exists dir)))
     (is (= :invalid-directory (reason #(candidate/prepare! (assoc task :directory (str repo "/nested"))))))
     (is (not (.exists (io/file repo "nested")))))))

(deftest capture-rejects-head-movement-and-foreign-checkout
  (fixture
   (fn [{:keys [repo dir task]}]
     (let [c (candidate/prepare! task)]
       (is (= :changed-checkout (reason #(candidate/capture! (assoc c :directory (.getCanonicalPath repo))))))
       (write! dir "src/a.clj" "committed by worker\n")
       (git dir "add" ".") (git dir "commit" "-qm" "unexpected commit")
       (is (= :changed-checkout (reason #(candidate/capture! c))))))))

(deftest capture-uses-raw-bytes-and-leaf-link-targets-without-clean-filters
  (fixture
   (fn [{:keys [repo dir task]}]
     (git repo "config" "filter.fixture.clean" "touch FILTER_RAN; cat")
     (git repo "config" "filter.fixture.required" "true")
     (let [c (candidate/prepare! (assoc task :allowed-paths ["src/" ".gitattributes"]))]
       (write! dir ".gitattributes" "src/*.clj filter=fixture\n")
       (write! dir "src/a.clj" "raw\n")
       (Files/createSymbolicLink (.toPath (io/file dir "src/link"))
                                (.toPath (io/file "../outside.txt")) (make-array FileAttribute 0))
       (let [receipt (candidate/capture! c)]
         (is (= :captured (:status receipt)))
         (is (not (.exists (io/file dir "FILTER_RAN"))))
         (is (= "raw" (git dir "show" (str (:tree receipt) ":src/a.clj"))))
         (is (= "../outside.txt" (git dir "show" (str (:tree receipt) ":src/link")))))))))

(deftest directory-links-never-read-through-to-other-files
  (fixture
   (fn [{:keys [dir task]}]
     (let [c (candidate/prepare! task)]
       (delete-tree! (io/file dir "src"))
       (Files/createSymbolicLink (.toPath (io/file dir "src"))
                                (.toPath (io/file "../repo/src")) (make-array FileAttribute 0))
       (is (= :unsupported-path (reason #(candidate/capture! c))))))))

(deftest binary-content-and-executable-mode-change-the-candidate-identity
  (fixture
   (fn [{:keys [dir task]}]
     (let [c (candidate/prepare! task)
           binary (io/file dir "src/data.bin")
           bytes (byte-array [0 1 2 3 127 -1])]
       (with-open [out (io/output-stream binary)] (.write out bytes))
       (let [before (candidate/capture! c)]
         (is (str/includes? (:diff before) "GIT binary patch"))
         (is (= (seq bytes) (seq (:out (shell/sh "git" "-C" (str dir) "show"
                                               (str (:tree before) ":src/data.bin") :out-enc :bytes)))))
         (.setExecutable (io/file dir "src/a.clj") true)
         (let [after (candidate/capture! c)]
           (is (not= (:tree before) (:tree after)))
           (is (str/includes? (:diff after) "new mode 100755"))))))))

(deftest shared-exclude-rules-cannot-hide-new-outside-files
  (fixture
   (fn [{:keys [repo dir task]}]
     (let [c (candidate/prepare! task)]
       (write! repo ".git/info/exclude" "hidden.txt\n")
       (write! repo ".git/fixture-global-ignore" "external.txt\n")
       (git repo "config" "core.excludesFile" (str (io/file repo ".git/fixture-global-ignore")))
       (write! dir "hidden.txt" "outside\n")
       (write! dir "external.txt" "also outside\n")
       (let [receipt (candidate/capture! c)]
         (is (= :outside-scope (:status receipt)))
         (is (= #{"hidden.txt" "external.txt"} (set (:outside-scope receipt))))
         (is (empty? (:ignored-paths receipt))))))))

(deftest converted-checkouts-are-rejected-before-any-worker
  (fixture
   (fn [{:keys [repo dir task]}]
     (write! repo ".gitattributes" "src/a.clj text eol=crlf\n")
     (git repo "add" ".gitattributes") (git repo "commit" "-qm" "CRLF fixture")
     (is (= :unsupported-checkout
            (reason #(candidate/prepare! (assoc task :base (git repo "rev-parse" "HEAD"))))))
     (is (.exists dir))
     (is (= "" (git repo "status" "--porcelain"))))))

(deftest case-only-renames-are-visible-or-explicitly-unsupported
  (fixture
   (fn [{:keys [dir task]}]
     (let [c (candidate/prepare! task)
           old (io/file dir "src/a.clj") new (io/file dir "src/A.clj")]
       ;; Files/move may treat a case-only destination as the same file and do
       ;; nothing on macOS. File.renameTo performs the actual name change.
       (is (.renameTo old new))
       (if (.exists old)
         (is (= :unsupported-path (reason #(candidate/capture! c))))
         (is (= #{"src/a.clj" "src/A.clj"} (set (:changed-paths (candidate/capture! c))))))))))

(deftest tracked-directory-replaced-by-file-is-captured
  (fixture
   (fn [{:keys [dir task]}]
     (let [c (candidate/prepare! (assoc task :allowed-paths ["src/" "src"]))]
       (delete-tree! (io/file dir "src"))
       (write! dir "src" "replacement\n")
       (let [receipt (candidate/capture! c)]
         (is (= :captured (:status receipt)))
         (is (= #{"src" "src/a.clj" "src/delete.clj"} (set (:changed-paths receipt)))))))))

(deftest invalid-utf8-paths-do-not-turn-into-missing-files
  (is (= :unsupported-path (reason #(#'candidate/nul-paths (byte-array [-1 0]))))))
