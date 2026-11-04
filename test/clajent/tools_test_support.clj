(ns clajent.tools-test-support
  (:require [clajent.git]
            [clajent.internal.strict-json :as json]
            [clajent.python-fixtures :as python]
            [clojure.data.json :as writer]
            [clojure.java.io :as io]))

(defn- delete-tree!
  "Delete file and, for a directory that is not a link, everything under it.
  Links are deleted, never followed, so a link a test makes to a directory
  elsewhere cannot take the cleanup outside the test's directory."
  [^java.io.File file]
  (when (java.nio.file.Files/isDirectory (.toPath file) (into-array java.nio.file.LinkOption
                                                                    [java.nio.file.LinkOption/NOFOLLOW_LINKS]))
    (run! delete-tree! (.listFiles file)))
  (.delete file))

(defn with-directory [f]
  (let [directory (io/file (System/getProperty "java.io.tmpdir") (str "clajent-tools-" (random-uuid)))]
    (.mkdirs directory)
    (try (f (.getCanonicalPath directory))
         (finally (delete-tree! directory)))))

(defn write! [directory path text]
  (let [file (io/file directory path)]
    (io/make-parents file)
    (spit file text :encoding "UTF-8")
    (.getAbsolutePath file)))

(defn with-gh [reply f]
  (with-directory
    (fn [directory]
      (let [binary (io/file (python/script! (io/file directory "gh") (python/fixture-path "gh.py")))
            invocation (io/file directory "invocation.json")]
        (write! directory "reply.json" (writer/write-str reply))
        (f {:cwd directory :binary (.getAbsolutePath binary)
            :env {"CLAJENT_GH_FIXTURE" directory "GH_REPO" "inherited/repo"}}
           #(when (.exists invocation) (json/read-document (slurp invocation :encoding "UTF-8"))))))))

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))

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
