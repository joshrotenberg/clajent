(ns clajent.cli-promote-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir recipe!]]
            [clajent.cli.promote :as promote]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest promote-project-recipe-to-user
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")
            user-path #(.getPath (io/file user %))]
        (recipe! (str work "/.cj") "tidy"
                 (str "(ns cj.project.tidy \"Tidy up.\"\n"
                      "  (:require [project.tidy-helpers :as h]))\n"
                      "(defn -main [& _] (project.tidy-helpers/clean (h/twice 2)))\n"
                      "(defn later [] ((requiring-resolve (symbol (str \"project\" \".other\") \"f\"))))\n"))
        (write! work ".cj/src/project/tidy_helpers.clj"
                "(ns project.tidy-helpers \"Helpers.\" (:require [project.text :as t]))\n(defn twice [n] (* 2 n))\n(defn clean [x] (t/s x))\n")
        (write! work ".cj/src/project/text.clj" "(ns project.text)\n(defn s [x] (str x))\n")
        (write! work ".cj/src/project/unused.clj" "(ns project.unused)\n")
        (with-redefs [skills/config-dir (constantly user)]
          (testing "dry run plans files and rewrites without writing"
            (let [p (promote/promote! work "tidy" {:dry-run? true})]
              (is (= {:recipe "tidy" :from :project :to :user :dry-run? true
                      :renames {'project.text 'user.text 'project.tidy-helpers 'user.tidy-helpers}
                      :remove (str "rm " work "/.cj/recipes/tidy.clj")}
                     (select-keys p [:recipe :from :to :dry-run? :renames :remove])))
              (is (= [(user-path "recipes/tidy.clj") (user-path "src/user/text.clj") (user-path "src/user/tidy_helpers.clj")]
                     (mapv :to (:files p))))
              (is (= [{:path (user-path "recipes/tidy.clj") :line 4 :reason :dynamic-load
                       :text "(defn later [] ((requiring-resolve (symbol (str \"project\" \".other\") \"f\"))))"}]
                     (:unrewritten p)))
              (is (not (.exists user)))))
          (testing "promotion copies and renames, leaving the source"
            (let [p (promote/promote! work "tidy" {})]
              (is (= 3 (count (:written p))))
              (is (= (str "(ns cj.project.tidy \"Tidy up.\"\n"
                          "  (:require [user.tidy-helpers :as h]))\n"
                          "(defn -main [& _] (user.tidy-helpers/clean (h/twice 2)))\n")
                     (first (str/split (slurp (user-path "recipes/tidy.clj")) #"\(defn later"))))
              (is (str/starts-with? (slurp (user-path "src/user/tidy_helpers.clj"))
                                    "(ns user.tidy-helpers \"Helpers.\" (:require [user.text :as t]))"))
              (is (= "(ns user.text)\n(defn s [x] (str x))\n" (slurp (user-path "src/user/text.clj"))))
              (is (not (.exists (io/file user "src/user/unused.clj"))))
              (is (.exists (io/file work ".cj/recipes/tidy.clj")))))
          (testing "a target with other content is refused; identical shared code is reused"
            (spit (user-path "recipes/tidy.clj") "changed")
            (is (= {:kind :target-exists :paths [(user-path "recipes/tidy.clj")]}
                   (error-data #(promote/promote! work "tidy" {:to :user}))))
            (.delete (io/file (user-path "recipes/tidy.clj")))
            (is (= [:new :same :same] (mapv :status (:files (promote/promote! work "tidy" {:to :user}))))))
          (testing "the default from the user layer is built-in, which needs a checkout"
            (is (= :not-a-checkout (:kind (error-data #(promote/promote! dir "tidy" {}))))))
          (testing "a missing project source is refused"
            (recipe! (str work "/.cj") "broken" "(ns broken \"B.\" (:require [project.absent]))")
            (is (= :missing-source (:kind (error-data #(promote/promote! work "broken" {}))))))
          (testing "--to built-in needs a user recipe"
            (is (= {:kind :not-found :layer :user :hint "cj run --all"}
                   (error-data #(promote/promote! work "broken" {:to :built-in})))))
          (testing "a target that is a directory is refused"
            (recipe! (str work "/.cj") "dir-target" "(ns dir-target \"D.\")\n")
            (.mkdirs (io/file user "recipes/dir-target.clj"))
            (is (= {:kind :target-exists :paths [(user-path "recipes/dir-target.clj")]}
                   (error-data #(promote/promote! work "dir-target" {})))))
          (testing "cj promote dispatches and prints the plan; --help prints usage"
            (recipe! (str work "/.cj") "via-cli" "(ns via-cli \"V.\")\n")
            (in-dir work
                    #(let [p (read-string (with-out-str (cli/dispatch ["promote" "via-cli" "--dry-run"])))]
                       (is (= {:recipe "via-cli" :from :project :to :user :dry-run? true}
                              (select-keys p [:recipe :from :to :dry-run?])))))
            (is (str/includes? (with-out-str (cli/dispatch ["promote" "--help"])) "cj promote NAME")))
          (testing "unknown recipes and arguments"
            (is (= :not-found (:kind (error-data #(promote/promote! work "nope" {})))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-args ["x" "--to" "project"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-args [])))))
            (is (= ["x" {:to :built-in :dry-run? true}] (promote/parse-args ["x" "--dry-run" "--to" "built-in"])))))))))

(deftest promote-user-recipe-to-built-in
  (with-directory
    (fn [dir]
      (let [user (io/file dir "config/cj")
            checkout (str dir "/checkout")]
        (write! checkout ".git/HEAD" "ref: refs/heads/main\n")
        (write! checkout "src/clajent/cli.clj" "(ns clajent.cli)")
        (.mkdirs (io/file checkout "recipes"))
        (recipe! (.getPath user) "plain" "(ns cj.user.plain \"Plain.\" (:require [clajent.gh :as gh]))\n")
        (recipe! (.getPath user) "needs-user" "(ns needs-user \"N.\" (:require [user.prompts :as p]))\n")
        (with-redefs [skills/config-dir (constantly user)]
          (is (= (.getCanonicalFile (io/file checkout)) (promote/checkout-root (str checkout "/src/clajent"))))
          (is (= :requires-layer-code (:kind (error-data #(promote/promote! checkout "needs-user" {})))))
          (let [p (promote/promote! (str checkout "/src") "plain" {})]
            (is (= :built-in (:to p)))
            (is (= [(str checkout "/recipes/plain.clj")] (:written p)))
            (is (= ["Add a test for plain in test/clajent/cli_plain_test.clj"] (:next p)))
            (is (= [] (:unrewritten p)))
            (is (= (slurp (io/file user "recipes/plain.clj")) (slurp (io/file checkout "recipes/plain.clj"))))))))))

(deftest promote-reports-run-time-user-code-for-built-in
  (with-directory
    (fn [dir]
      (let [user (io/file dir "config/cj")
            checkout (str dir "/checkout")]
        (write! checkout ".git/HEAD" "ref: refs/heads/main\n")
        (write! checkout "src/clajent/cli.clj" "(ns clajent.cli)")
        (.mkdirs (io/file checkout "recipes"))
        (recipe! (.getPath user) "late" (str "(ns late \"L.\")\n"
                                             "(defn -main [& _] ((requiring-resolve 'user.prompts/x)))\n"))
        (with-redefs [skills/config-dir (constantly user)]
          (is (= [{:path (str checkout "/recipes/late.clj") :line 2 :reason :names-user
                   :text "(defn -main [& _] ((requiring-resolve 'user.prompts/x)))"}]
                 (:unrewritten (promote/promote! checkout "late" {:dry-run? true})))))))))

(deftest promote-rewrites-quoted-symbols
  (is (= "(require 'user.text) #'user.text/s {'user.text/s 1} \"user.text\" project.textual"
         (promote/rewrite "(require 'project.text) #'project.text/s {'project.text/s 1} \"project.text\" project.textual"
                          {'project.text 'user.text}))))

(deftest promote-unrewritten-lines
  (let [text (str "(ns r (:require [project a b] [clojure.string :as str]))\n"
                  ";; see project.clj\n"
                  "(require 'clojure.set)\n"
                  "(alter-var-root #'project.text/s identity)\n"
                  "(require (symbol n))\n"
                  "(require\n"
                  "  'clojure.walk)\n")]
    (is (= [{:path "r.clj" :reason :ns-requires :requires '[project.a project.b]}
            {:path "r.clj" :line 4 :reason :names-project :text "(alter-var-root #'project.text/s identity)"}
            {:path "r.clj" :line 5 :reason :dynamic-load :text "(require (symbol n))"}
            {:path "r.clj" :line 6 :reason :dynamic-load :text "(require"}]
           (promote/unrewritten "r.clj" text)))))

(deftest promote-reports-partial-writes
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")]
        (recipe! (str work "/.cj") "w" "(ns w \"W.\" (:require [project.w]))\n")
        (write! work ".cj/src/project/w.clj" "(ns project.w)\n")
        (write! (.getPath user) "src" "a file where a directory belongs")
        (with-redefs [skills/config-dir (constantly user)]
          (is (= {:kind :write-failed :path (.getPath (io/file user "src/user/w.clj"))
                  :written [(.getPath (io/file user "recipes/w.clj"))]}
                 (error-data #(promote/promote! work "w" {})))))))))

(deftest copy-built-in-recipe
  (with-directory
    (fn [dir]
      (let [work (str dir "/work")
            user (io/file dir "config/cj")
            built-in (.getCanonicalPath (io/file (skills/source-root) "recipes" "review-pr.clj"))
            project-path (str work "/.cj/recipes/review-pr.clj")]
        (with-redefs [skills/config-dir (constantly user)]
          (testing "--dry-run plans the copy into the project and writes nothing"
            (let [p (promote/copy! work "review-pr" {:dry-run? true})]
              (is (= {:recipe "review-pr" :as "review-pr" :from :built-in :to :project :dry-run? true
                      :renames {'cj.recipes.review-pr 'cj.project.review-pr}
                      :files [{:from built-in :to project-path :status :new}]
                      :unrewritten []
                      :shadows [{:layer :built-in :path built-in}]}
                     (dissoc p :note)))
              (is (str/includes? (:note p) "shadows the built-in"))
              (is (not (.exists (io/file project-path))))))
          (testing "the copy renames the ns, keeps the rest, and shadows the built-in"
            (is (= [project-path] (:written (promote/copy! work "review-pr" {}))))
            (let [text (slurp project-path)]
              (is (str/starts-with? text "(ns cj.project.review-pr\n"))
              (is (= (str/replace (slurp built-in) "cj.recipes.review-pr" "cj.project.review-pr") text))
              (is (= (skills/ns-attrs (skills/ns-form (io/file built-in)))
                     (skills/ns-attrs (skills/ns-form (io/file project-path))))
                  ":cj/args, :cj/tier and :cj/examples are kept"))
            (is (= [["review-pr" :built-in false :project] ["review-pr" :project true nil]]
                   (->> (skills/discover-all work :recipes)
                        (filter #(= "review-pr" (:name %)))
                        (mapv (juxt :name :layer :active? :shadowed-by))))))
          (testing "an existing file with other content is not overwritten"
            (spit project-path "edited")
            (is (= {:kind :target-exists :paths [project-path]}
                   (error-data #(promote/copy! work "review-pr" {}))))
            (is (= "edited" (slurp project-path))))
          (testing "--as copies under a new name that shadows nothing"
            (let [p (promote/copy! work "review-pr" {:as "house-review"})]
              (is (= {'cj.recipes.review-pr 'cj.project.house-review} (:renames p)))
              (is (not (contains? p :shadows)))
              (is (str/starts-with? (slurp (str work "/.cj/recipes/house-review.clj")) "(ns cj.project.house-review\n"))))
          (testing "--to user copies into the user recipes directory"
            (let [p (promote/copy! work "work-issues" {:to :user})
                  text (slurp (io/file user "recipes/work-issues.clj"))]
              (is (= [(.getPath (io/file user "recipes/work-issues.clj"))] (:written p)))
              (is (str/starts-with? text "(ns cj.user.work-issues\n"))
              (is (str/includes? text "[cj.recipes.work-issue :as work-issue]") "requires of other built-ins stay")))
          (testing "into the project, a user recipe is the source; a one-word ns is renamed only in the ns form"
            (recipe! (.getPath user) "tidy" "(ns tidy \"Tidy: run cj run tidy.\" (:require [user.helpers :as h]))\n(defn -main [& _] (h/x))\n")
            (let [p (promote/copy! work "tidy" {})]
              (is (= [:user {'tidy 'cj.project.tidy}] [(:from p) (:renames p)]))
              (is (= :ns-requires (:reason (first (:unrewritten p)))) "project code requiring user.* is reported")
              (is (= "(ns cj.project.tidy \"Tidy: run cj run tidy.\" (:require [user.helpers :as h]))\n(defn -main [& _] (h/x))\n"
                     (slurp (str work "/.cj/recipes/tidy.clj"))))))
          (testing "a one-word ns after metadata is renamed; a rename that does not take is an error"
            (recipe! (.getPath user) "meta" "(ns ^:x meta \"M.\")\n(defn -main [& _] 1)\n")
            (promote/copy! work "meta" {})
            (is (= "(ns ^:x cj.project.meta \"M.\")\n(defn -main [& _] 1)\n" (slurp (str work "/.cj/recipes/meta.clj"))))
            (recipe! (.getPath user) "odd" "(ns #_ignored odd \"O.\")\n(defn -main [& _] 1)\n")
            (is (= :rename-failed (:kind (error-data #(promote/copy! work "odd" {})))))
            (is (not (.exists (io/file work ".cj/recipes/odd.clj")))))
          (testing "the note names built-ins that keep requiring the original"
            (is (str/includes? (:note (promote/copy! work "work-issue" {:dry-run? true}))
                               "work-issues require cj.recipes.work-issue and keep using the built-in")))
          (testing "--to user reports a project recipe that shadows the copy"
            (let [p (promote/copy! work "review-pr" {:to :user :dry-run? true})]
              (is (= [{:layer :project :path project-path}] (:shadowed-by p)))
              (is (str/includes? (:note p) "The project recipe review-pr shadows the copy"))))
          (testing "cj copy dispatches and prints the plan"
            (in-dir work
                    #(let [p (read-string (with-out-str (cli/dispatch ["copy" "work-issue" "--as" "fix" "--dry-run"])))]
                       (is (= {:recipe "work-issue" :as "fix" :to :project :dry-run? true}
                              (select-keys p [:recipe :as :to :dry-run?])))))
            (is (str/includes? (with-out-str (cli/dispatch ["copy" "--help"])) "cj copy NAME")))
          (testing "unknown recipes and arguments"
            (is (= :not-found (:kind (error-data #(promote/copy! work "nope" {})))))
            (is (= :not-found (:kind (error-data #(promote/copy! work "tidy" {:to :user}))))
                "a user recipe has no lower layer to copy from into user")
            (is (= :invalid-input (:kind (error-data #(promote/copy! work "review-pr" {:as "../x"})))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args ["x" "--to" "built-in"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args ["x" "--as"])))))
            (is (= :invalid-input (:kind (error-data #(promote/parse-copy-args [])))))
            (is (= ["x" {:to :user :as "y" :dry-run? true}]
                   (promote/parse-copy-args ["x" "--dry-run" "--as" "y" "--to" "user"])))))))))
