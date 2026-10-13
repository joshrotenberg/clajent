(ns clajent.toolbox-test
  (:require [clajent.repl :as demo]
            [clajent.toolbox :as toolbox]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-directory [f]
  (let [directory (io/file (System/getProperty "java.io.tmpdir")
                           (str "clajent-toolbox-test-" (random-uuid)))]
    (.mkdirs directory)
    (try (f (.getCanonicalPath directory))
         (finally
           (doseq [file (reverse (file-seq directory))]
             (.delete file))))))

(defn- git! [directory & args]
  (let [result (apply shell/sh
                      (concat ["git" "-c" "core.hooksPath=/dev/null"
                               "-c" "user.name=Clajent Fixture"
                               "-c" "user.email=fixture@example.invalid"
                               "-c" "commit.gpgSign=false"]
                              args [:dir directory]))]
    (when-not (zero? (:exit result))
      (throw (ex-info "Test Git command failed" result)))
    (str/trim (:out result))))

(defn- committed-repo! [directory]
  (git! directory "init" "--initial-branch=main")
  (spit (io/file directory "price.clj") "(defn price [n] (* n 0.8))\n")
  (git! directory "add" "price.clj")
  (git! directory "commit" "-m" "Base price")
  (let [base (git! directory "rev-parse" "HEAD")]
    (spit (io/file directory "price.clj") "(defn price [n] (* n 20))\n")
    (git! directory "add" "price.clj")
    (git! directory "commit" "-m" "Changed price")
    {:base base :revision (git! directory "rev-parse" "HEAD")}))

(defn- error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))

(deftest context-pins-commits-and-ignores-working-files-and-common-git-rendering-config
  (with-directory
    (fn [directory]
      (let [{:keys [base revision]} (committed-repo! directory)
            before (toolbox/review-context directory "HEAD~1" "HEAD" "percentage arithmetic")]
        (is (= base (get-in before [:source :base])))
        (is (= revision (get-in before [:source :revision])))
        (is (= revision (get-in before [:input :revision])))
        (is (= {:id base :subject "Base price"} (get-in before [:facts :base])))
        (is (= [{:status "M" :path "price.clj"}] (get-in before [:facts :changed-files])))
        (is (str/includes? (get-in before [:input :diff]) "+(defn price [n] (* n 20))"))
        (spit (io/file directory "price.clj") "DIRTY FILE MUST NOT ENTER CONTEXT\n")
        (git! directory "config" "core.abbrev" "5")
        (git! directory "config" "diff.context" "0")
        (git! directory "config" "diff.noprefix" "true")
        (git! directory "config" "diff.algorithm" "histogram")
        (git! directory "config" "diff.suppressBlankEmpty" "true")
        (is (= before (toolbox/review-context directory base revision "percentage arithmetic")))
        (is (= before (edn/read-string (pr-str before))))))))

(deftest saved-context-reused-after-head-and-working-tree-change
  (with-directory
    (fn [directory]
      (let [{:keys [base revision]} (committed-repo! directory)
            context (toolbox/review-context directory base revision "review math")
            path (toolbox/write-edn! (io/file directory "context.edn") context)
            prepared (toolbox/prepare context directory)]
        (spit (io/file directory "price.clj") "(defn unrelated [] :new-head)\n")
        (git! directory "add" "price.clj")
        (git! directory "commit" "-m" "Later unrelated commit")
        (let [later (toolbox/prepare (toolbox/read-edn path) directory)]
          (is (= (:requests prepared) (:requests later)))
          (is (= (:plans prepared) (:plans later)))
          (is (not= revision (git! directory "rev-parse" "HEAD")))
          (is (= (get-in later [:requests :claude :prompt])
                 (get-in later [:requests :codex :prompt])))
          (is (str/includes? (get-in later [:requests :claude :prompt])
                             (pr-str (:facts context))))
          (is (str/includes? (get-in later [:requests :claude :prompt]) revision))
          (is (= (toolbox/plans-artifact later)
                 (edn/read-string (pr-str (toolbox/plans-artifact later))))))))))

(deftest context-rejects-invalid-arguments-without-treating-refs-as-flags
  (with-directory
    (fn [directory]
      (committed-repo! directory)
      (is (= :invalid-toolbox-input
             (:kind (error-data #(toolbox/review-context "." "HEAD~1" "HEAD" "focus")))))
      (is (= :invalid-toolbox-input
             (:kind (error-data #(toolbox/review-context directory "HEAD~1" "HEAD" "")))))
      (is (= :context-command-failed
             (:kind (error-data #(toolbox/review-context directory "HEAD~1" "--help" "focus"))))))))

(deftest artifacts-reject-trailing-forms-and-custom-readers
  (with-directory
    (fn [directory]
      (let [path (io/file directory "artifact.edn")]
        (spit path "{:first 1} {:second 2}")
        (is (= :invalid-toolbox-input (:kind (error-data #(toolbox/read-edn path))))))
      (let [path (io/file directory "tagged.edn")
            invoked (atom false)]
        (spit path "#toolbox/eval {:code :must-not-execute}")
        (binding [*data-readers* {'toolbox/eval (fn [value] (reset! invoked true) value)}]
          (is (= :invalid-toolbox-input (:kind (error-data #(toolbox/read-edn path))))))
        (is (false? @invoked)))
      (let [path (toolbox/write-edn! (io/file directory "plain.edn")
                                    {:unicode "λ" :forms '(+ 1 2) :data nil})]
        (is (= {:unicode "λ" :forms '(+ 1 2) :data nil} (toolbox/read-edn path)))))))

(defn- result-artifact [claude codex]
  {:format :clajent/review-results-v1
   :context (toolbox/fixed-context)
   :requests {}
   :results {:claude claude :codex codex}})

(def accepted-result
  {:status :completed :text "provider answer"
   :data {"revision" (:revision demo/fixed-input) "findings" ["fixture finding"]}})

(deftest collection-keeps-reports-separate-and-presents-only-accepted-findings
  (let [rejected (assoc-in accepted-result [:data "revision"] "wrong-revision")
        source (result-artifact accepted-result rejected)
        report (toolbox/findings source)]
    (is (= {:claude ["fixture finding"]} (:findings report)))
    (is (= :accepted (get-in report [:reports :claude :status])))
    (is (= :rejected (get-in report [:reports :codex :status])))
    (is (= :completed (get-in source [:results :codex :status])))
    (is (= :completed (get-in report [:executions :codex :status])))
    (is (= :not-verified (:review-quality report)))
    (is (= report (edn/read-string (pr-str report)))))
  (let [report (toolbox/findings (result-artifact accepted-result {:status :failed :error {:kind :provider}}))]
    (is (= :not-evaluated (get-in report [:reports :codex :status])))
    (is (not (contains? (:findings report) :codex)))))

(deftest only-terminal-data-is-saved
  (is (= :invalid-toolbox-input
         (:kind (error-data #(toolbox/results-artifact {:results {:claude :waiting :codex accepted-result}})))))
  (is (= :invalid-toolbox-input
         (:kind (error-data #(toolbox/findings (assoc (result-artifact accepted-result accepted-result)
                                                     :results {}))))))
  (is (= :invalid-toolbox-input
         (:kind (error-data #(toolbox/task! "plans" []))))))

(deftest synthetic-fixture-runs-both-providers-with-distinct-evidence
  (with-directory
    (fn [directory]
      (let [paths (toolbox/fixture! directory)
            results (toolbox/read-edn (:results paths))
            findings (toolbox/read-edn (:findings paths))
            reread-path (toolbox/collect-artifact! (:results paths) (io/file directory "collected-again.edn"))]
        (is (= #{:context :plans :results :findings} (set (keys paths))))
        (is (= :synthetic (get-in results [:context :source :kind])))
        (is (= #{:claude :codex} (set (keys (:results results)))))
        (doseq [provider [:claude :codex]]
          (is (= :completed (get-in results [:results provider :status])))
          (is (= :accepted (get-in findings [:reports provider :status])))
          (is (= (if (= provider :codex) "ab482cab-46e9-48fa-a551-870caee2abda"
                     "synthetic-toolbox-claude")
                 (get-in results [:results provider :session :id])))
          (is (= ["Synthetic fixture finding; no model reviewed this diff."]
                 (get-in findings [:findings provider]))))
        (is (not= (get-in results [:results :claude :run-id])
                  (get-in results [:results :codex :run-id])))
        (is (= findings (toolbox/read-edn reread-path)))
        (is (= (get-in results [:requests :claude :prompt])
               (get-in results [:requests :codex :prompt])))))))
