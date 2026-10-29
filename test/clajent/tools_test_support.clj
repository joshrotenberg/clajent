(ns clajent.tools-test-support
  (:require [clajent.internal.strict-json :as json]
            [clajent.python-fixtures :as python]
            [clojure.data.json :as writer]
            [clojure.java.io :as io]))

(defn with-directory [f]
  (let [directory (io/file (System/getProperty "java.io.tmpdir") (str "clajent-tools-" (random-uuid)))]
    (.mkdirs directory)
    (try (f (.getCanonicalPath directory))
         (finally (doseq [file (reverse (file-seq directory))] (.delete file))))))

(defn write! [directory path text]
  (let [file (io/file directory path)]
    (io/make-parents file)
    (spit file text :encoding "UTF-8")
    (.getAbsolutePath file)))

(defn with-gh [reply f]
  (with-directory
    (fn [directory]
      (let [binary (io/file (python/script! (io/file directory "gh") "test/fixtures/gh.py"))
            invocation (io/file directory "invocation.json")]
        (write! directory "reply.json" (writer/write-str reply))
        (f {:cwd directory :binary (.getAbsolutePath binary)
            :env {"CLAJENT_GH_FIXTURE" directory "GH_REPO" "inherited/repo"}}
           #(when (.exists invocation) (json/read-document (slurp invocation :encoding "UTF-8"))))))))

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))
