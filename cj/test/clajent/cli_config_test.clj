(ns clajent.cli-config-test
  (:require [clajent.cli :as cli]
            [clajent.cli.config]
            [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest config-command
  (with-directory
    (fn [dir]
      (write! dir "user/cj/cj.edn" "{:tiers {:fast {:provider :codex}}}")
      (write! dir "work/.cj/cj.edn" "{:recipes {review-pr {:tier :fast}}}")
      (with-redefs [skills/config-dir (constantly (io/file dir "user/cj"))
                    clajent.cli.config/codex-config-file (constantly (io/file dir "no-codex.toml"))
                    init/sign-in-status (constantly {:signed-in? true})]
        (let [work (str dir "/work")]
          (is (= {:tiers {:default {:provider :auto} :fast {:provider :codex}}
                  :recipes {'review-pr {:tier :fast}}}
                 (cli/config-command work [])))
          (is (= {[:tiers :default :provider] :built-in
                  [:tiers :fast :provider] :user
                  [:recipes 'review-pr :tier] :project}
                 (into {} (:origin (cli/config-command work ["--origin"])))))
          (is (= {:path (str dir "/user/cj/cj.edn") :exists? true}
                 (get-in (init/doctor work) [:config :layers :user])))
          (is (not (contains? (:config (init/doctor work)) :hint)))
          (is (= :config-exists (:kind (error-data #(cli/config-command work ["init"])))))))
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                    init/sign-in-status (constantly {:signed-in? true})]
        (is (str/includes? (get-in (init/doctor (str dir "/work")) [:config :hint]) "cj config init")
            "doctor hints at cj config init without a user config")))))

(deftest config-init-arguments
  (let [seen (atom [])]
    (with-redefs [clajent.cli.config/init! (fn [opts] (swap! seen conj opts) opts)]
      (doseq [args [["init"] ["init" "--dry-run"] ["init" "--no-house-rules"] ["init" "--no-house-rules" "--dry-run"]]]
        (cli/config-command "/tmp" args))
      (is (= [{:dry-run? false :no-house-rules? false} {:dry-run? true :no-house-rules? false}
              {:dry-run? false :no-house-rules? true} {:dry-run? true :no-house-rules? true}]
             @seen))
      (doseq [args [["init" "--force"] ["init" "--dry-run" "extra"] ["--no-house-rules"]]]
        (is (= :invalid-input (:kind (error-data #(cli/config-command "/tmp" args)))) (pr-str args))))))
