(ns clajent.git-test
  "Adapted from Babagent's Git tests, with literal-path regressions."
  (:require [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(defn- g [directory & args]
  (apply git/git directory "-c" "core.hooksPath=/dev/null" "-c" "commit.gpgSign=false"
         "-c" "user.email=fixture@example.invalid" "-c" "user.name=Fixture" args))

(defn- init! [directory]
  (g directory "init" "--initial-branch=main"))

(deftest parses-porcelain-v2
  (let [text (str "# branch.oid abc123\u0000# branch.head main\u0000"
                  "# branch.upstream origin/main\u0000# branch.ab +2 -1\u0000"
                  "1 .M N... 100644 100644 100644 aaa bbb src/a b.clj\u0000"
                  "2 R. N... 100644 100644 100644 aaa bbb R100 new.clj\u0000old.clj\u0000"
                  "u UU N... 100644 100644 100644 100644 a b c conflict.clj\u0000"
                  "? notes.txt\u0000")]
    (is (= {:branch {:oid "abc123" :head "main" :upstream "origin/main" :ahead 2 :behind 1}
            :changes [{:path "src/a b.clj" :staged :unmodified :unstaged :modified}
                      {:path "new.clj" :from "old.clj" :staged :renamed :unstaged :unmodified}
                      {:path "conflict.clj" :staged :unmerged :unstaged :unmerged}]
            :untracked ["notes.txt"]}
           (git/parse-status text)))))

(deftest reads-a-real-repository
  (with-directory
    (fn [directory]
      (init! directory)
      (write! directory "a.txt" "one\ntwo\n")
      (g directory "add" "a.txt")
      (g directory "commit" "-m" "feat: first")
      (write! directory "a.txt" "one\ntwo\nthree\n")
      (write! directory "b.txt" "new")
      (let [status (git/status directory)]
        (is (= "main" (get-in status [:branch :head])))
        (is (= [{:path "a.txt" :staged :unmodified :unstaged :modified}] (:changes status)))
        (is (= ["b.txt"] (:untracked status))))
      (is (= ["feat: first"] (mapv :subject (git/log directory {:n 5}))))
      (is (= [{:path "a.txt" :added 1 :deleted 0}] (git/diff-stat directory)))
      (is (= (git/resolve-commit directory "HEAD") (:sha (first (git/log directory)))))
      (g directory "add" "a.txt")
      (g directory "commit" "-m" "feat: second")
      (is (= ["feat: second" "feat: first"] (mapv :subject (git/log directory {:n 2}))))
      (is (= ["feat: second"] (mapv :subject (git/log directory {:n 1})))))))

(deftest paths-are-literal-through-real-git-status-and-diff
  (with-directory
    (fn [directory]
      (init! directory)
      (let [old "old name\tλ\n.txt" new " new name\tλ\n.txt" untracked "untracked\tλ\n.txt"]
        (write! directory old "one\ntwo\n")
        (g directory "add" "--" old)
        (g directory "commit" "-m" "subject with \u001f separator")
        (g directory "mv" "--" old new)
        (write! directory untracked "new\n")
        (is (= [{:path new :from old :staged :renamed :unstaged :unmodified}]
               (:changes (git/status directory))))
        (is (= [untracked] (:untracked (git/status directory))))
        (is (= "subject with \u001f separator" (:subject (first (git/log directory)))))
        (write! directory new "one\ntwo\nthree\n")
        (g directory "config" "diff.renames" "true")
        (is (= [{:path new :from old :added 1 :deleted 0}]
               (git/diff-stat directory "HEAD")))))))

(deftest parses-diff-stat-with-binary-files-and-renames
  (is (= [{:path "a\tb\nc" :added 1 :deleted 2}
          {:path "binary" :added nil :deleted nil}
          {:path "new\tname" :from "old\nname" :added 0 :deleted 0}]
         (git/parse-diff-stat (str "1\t2\ta\tb\nc\u0000-\t-\tbinary\u0000"
                                   "0\t0\t\u0000old\nname\u0000new\tname\u0000")))))

(deftest status-does-not-refresh-the-index-and-is-independent-of-display-config
  (with-directory
    (fn [directory]
      (init! directory)
      (write! directory "tracked.txt" "same content\n")
      (g directory "add" "tracked.txt")
      (g directory "commit" "-m" "fixture")
      (let [tracked (io/file directory "tracked.txt")
            index (io/file directory ".git/index")
            before (vec (java.nio.file.Files/readAllBytes (.toPath index)))]
        (is (.setLastModified tracked (+ (.lastModified tracked) 10000)))
        (is (empty? (:changes (git/status directory))))
        (is (= before (vec (java.nio.file.Files/readAllBytes (.toPath index))))))
      (g directory "config" "status.showUntrackedFiles" "no")
      (g directory "config" "status.renames" "false")
      (g directory "mv" "tracked.txt" "renamed.txt")
      (write! directory "untracked.txt" "new\n")
      (let [status (git/status directory)]
        (is (= ["untracked.txt"] (:untracked status)))
        (is (= [{:path "renamed.txt" :from "tracked.txt"
                 :staged :renamed :unstaged :unmodified}] (:changes status)))))))

(deftest diff-stat-is-root-relative-and-detects-renames-despite-display-config
  (with-directory
    (fn [directory]
      (init! directory)
      (write! directory "root.txt" "one\n")
      (write! directory "sub/old.txt" "same\n")
      (g directory "add" ".")
      (g directory "commit" "-m" "fixture")
      (g directory "mv" "sub/old.txt" "sub/new.txt")
      (write! directory "root.txt" "one\ntwo\n")
      (g directory "config" "diff.renames" "false")
      (g directory "config" "diff.relative" "true")
      (is (= [{:path "root.txt" :added 1 :deleted 0}
              {:path "sub/new.txt" :from "sub/old.txt" :added 0 :deleted 0}]
             (git/diff-stat (str directory "/sub") "HEAD"))))))

(deftest log-decodes-utf8-despite-native-output-encoding-config
  (with-directory
    (fn [directory]
      (init! directory)
      (write! directory "tracked.txt" "one\n")
      (g directory "add" ".")
      (g directory "commit" "-m" "café")
      (g directory "config" "i18n.logOutputEncoding" "ISO-8859-1")
      (is (= "café" (:subject (first (git/log directory))))))))

(deftest invalid-input-and-malformed-output-fail-explicitly
  (is (= :invalid-input (:kind (error-data #(git/status ".")))))
  (let [error (try (git/status nil) nil (catch clojure.lang.ExceptionInfo e e))]
    (is (= ":cwd is required: an absolute directory" (ex-message error)))
    (is (= {:argument :cwd :kind :invalid-input} (ex-data error))))
  (doseq [text ["unterminated" "2 R. bad\u0000" "1 ? bad\u0000"]]
    (is (= :invalid-command-output (:kind (error-data #(git/parse-status text))))))
  (doseq [text ["1\t2\t\u0000old\u0000" "x\t2\tfile\u0000"]]
    (is (= :invalid-command-output (:kind (error-data #(git/parse-diff-stat text))))))
  (with-directory
    (fn [directory]
      (init! directory)
      (testing "revision-looking options are resolved as revisions, not executed as flags"
        (is (= :command-failed (:kind (error-data #(git/resolve-commit directory "--help"))))))
      (doseq [options [{:n 0} {:n 1.5} {:n 10001} {:task :bba}]]
        (is (= :invalid-input (:kind (error-data #(git/log directory options))))))
      (is (not (contains? (error-data #(git/git directory "not-a-command")) :babashka/exit)))
      (is (.isDirectory (io/file directory))))))
