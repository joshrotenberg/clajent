(ns clajent.cli-src-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [recipe! recipe-entry]]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.src :as src]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest source-roots-load-user-and-project-code
  (with-directory
    (fn [dir]
      (let [user-root (io/file dir "config/cj/src")
            project-root (io/file dir "work/.cj/src")
            roots [[:user user-root] [:project project-root]]]
        (write! user-root "user/cj_test_prompts.clj"
                "(ns user.cj-test-prompts \"Prompts.\")\n(defn review \"A review prompt.\" [x] (str \"review \" x))")
        (write! project-root "project/cj_test_helpers.clj"
                "(ns project.cj-test-helpers \"Helpers.\")\n(defn twice \"Double n.\" [n] (* 2 n))")
        (recipe! (str dir "/work/.cj") "uses-roots"
                 (str "(ns t.uses-roots \"Uses both roots.\"\n"
                      "  (:require [project.cj-test-helpers :as h] [user.cj-test-prompts :as p]))\n"
                      "(defn -main [& _] [(h/twice 21) (p/review \"pr\")])"))
        (testing "absent roots are skipped"
          (is (= [] (src/add-to-classpath! [[:user (io/file dir "absent")] [:project (io/file dir "also-absent")]]))))
        (is (= (mapv #(.getCanonicalPath ^java.io.File (second %)) roots) (src/add-to-classpath! roots)))
        (is (= [42 "review pr"] (recipes/run-recipe (recipe-entry (str dir "/work/.cj") "uses-roots") [])))
        (is (= [42 "review x"]
               (cli/eval-forms dir (str "(require (quote project.cj-test-helpers) (quote user.cj-test-prompts))"
                                    "[(project.cj-test-helpers/twice 21) (user.cj-test-prompts/review \"x\")]"))))
        (is (str/includes? (cli/doc-text dir "project.cj-test-helpers") "twice  Double n."))
        (is (str/starts-with? (cli/doc-text dir "user.cj-test-prompts/review")
                              "user.cj-test-prompts/review\n\n  (review x)\n\nA review prompt."))))))

(deftest reads-ns-requires
  (is (= '#{a.b c d.e d.f.g h}
         (src/ns-requires '(ns x "Doc." {:k 1} (:require [a.b :as b] c [d e [f.g :as g]]) (:use h) (:import (java.io File)))))))

(deftest source-root-warnings
  (with-directory
    (fn [dir]
      (let [user-root (io/file dir "user-src")
            project-root (io/file dir "project-src")
            recipes-dir (io/file dir "recipes")
            check #(src/warnings [[:user user-root] [:project project-root]] recipes-dir)
            path #(.getCanonicalPath (io/file dir %))]
        (testing "no roots, no warnings"
          (is (= [] (check))))
        (write! user-root "user/ok.clj" "(ns user.ok)")
        (write! user-root ".DS_Store" "")
        (write! project-root "project/ok.clj" "(ns project.ok (:require [project.other]))")
        (write! recipes-dir "fine.clj" "(ns fine (:require [clajent.gh :as gh]))")
        (testing "files under their prefix and project-only requires are fine"
          (is (= [] (check))))
        (write! user-root "helpers.clj" "(ns helpers)")
        (write! project-root "user/x.clj" "(ns user.x)")
        (write! project-root "project/bad.clj" "(ns project.bad (:require [user.prompts :as p] [user util]))")
        (write! recipes-dir "bad.clj" "(ns bad \"Doc.\" (:require [user.helpers :as h]))\n(defn -main [] (h/x))")
        (is (= [{:kind :wrong-prefix :layer :user :path (path "user-src/helpers.clj") :expected "user/"}
                {:kind :wrong-prefix :layer :project :path (path "project-src/user/x.clj") :expected "project/"}
                {:kind :project-requires-user :path (path "recipes/bad.clj") :requires '[user.helpers]}
                {:kind :project-requires-user :path (path "project-src/project/bad.clj") :requires '[user.prompts user.util]}]
               (check)))))))
