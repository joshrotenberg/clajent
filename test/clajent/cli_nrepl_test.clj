(ns clajent.cli-nrepl-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir recipe!]]
            [clajent.cli.api :as api]
            [clajent.cli.nrepl :as nrepl]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def echo-recipe
  (str "(ns cj.project.echo\n"
       "  \"Return the parsed arguments.\"\n"
       "  {:cj/args [{:name :n :type :int :positional true :required true}\n"
       "             {:name :mode :type :keyword :default :slow}\n"
       "             {:name :flag :type :boolean}\n"
       "             {:name :tags :rest true}]\n"
       "   :cj/tier :default})\n"
       "(defn -main [opts] opts)\n"))

(defn- failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)])))

(defn- with-project
  "Call f with a directory holding recipes echo and failing, as the working
  directory, with an empty user layer."
  [f]
  (with-directory
    (fn [dir]
      (recipe! (str dir "/.cj") "echo" echo-recipe)
      (recipe! (str dir "/.cj") "failing" "(ns cj.project.failing \"Fail.\")\n(defn -main [& _] {:status :failed})\n")
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (in-dir dir #(f dir))))))

(deftest recipe-args-writes-cj-run-arguments
  (is (= #{"--pr=42" "--tier=strong" "--flag=false" "--tags=a" "--tags=b" "--kind=x/y"}
         (set (api/recipe-args {:pr 42 :tier :strong :flag false :tags ["a" "b"] :kind :x/y :skipped nil}))))
  (is (= ["1" "--flag" "2"] (api/recipe-args ["1" "--flag" 2])))
  (is (= [] (api/recipe-args nil)))
  (is (= :invalid-input (:kind (second (failure #(api/recipe-args "review-pr 42")))))))

(deftest run-recipe-matches-cj-run
  (with-project
    (fn [_]
      (testing "a map gives the result cj run prints for the same arguments"
        (is (= (edn/read-string (with-out-str (cli/dispatch ["run" "echo" "2" "--mode" "fast" "--flag"
                                                             "--tags" "a" "--tags" "b" "--tier" "strong"])))
               (api/run-recipe "echo" {:n 2 :mode :fast :flag true :tags ["a" "b"] :tier :strong})
               {:n 2 :mode :fast :flag true :tags ["a" "b"] :tier :strong})))
      (testing "argument errors are cj run's"
        (doseq [[opts argv] [[{} []]
                             [{:n "two"} ["two"]]
                             [{:n 1 :colour "red"} ["1" "--colour" "red"]]
                             [{:n 1 :flag "yes"} ["1" "--flag=yes"]]
                             [{:n 1 :tier :nonesuch} ["1" "--tier" "nonesuch"]]
                             [["1" "--n" "2"] ["1" "--n" "2"]]]]
          (let [expected (failure #(cli/dispatch (into ["run" "echo"] argv)))]
            (is (= :invalid-input (:kind (second expected))) (pr-str argv))
            (is (= expected (failure #(api/run-recipe "echo" opts))) (pr-str opts)))))
      (testing "an unknown recipe is cj run's error"
        (is (= (failure #(cli/dispatch ["run" "nonesuch"])) (failure #(api/run-recipe "nonesuch")))))
      (testing "a failed result is returned"
        (is (= {:status :failed} (api/run-recipe "failing")))))))

(deftest docs-and-listings-match-cj
  (with-project
    (fn [_]
      (is (= (edn/read-string (with-out-str (cli/dispatch ["run"]))) (api/recipes)))
      (is (some #{"echo"} (map :name (api/recipes))))
      (is (= (edn/read-string (with-out-str (cli/dispatch ["skills"]))) (api/skills)))
      (is (= (with-out-str (cli/dispatch ["skills" "cj"])) (api/skills "cj")))
      (is (= (with-out-str (cli/dispatch ["doc" "echo"])) (str (api/recipe-doc "echo") "\n")))
      (is (= (failure #(cli/dispatch ["skills" "nonesuch"])) (failure #(api/skills "nonesuch"))))
      (is (= (failure #(cli/dispatch ["run" "nonesuch" "--help"])) (failure #(api/recipe-doc "nonesuch")))))))

(deftest parses-nrepl-arguments
  (is (= {:port 0} (nrepl/parse-args [])))
  (is (= {:port 7888 :jvm? true} (nrepl/parse-args ["--port" "7888" "--jvm"])))
  (doseq [args [["--port"] ["--port" "x"] ["--port" "70000"] ["--host" "0.0.0.0"]]]
    (is (= :invalid-input (:kind (second (failure #(nrepl/parse-args args))))) (pr-str args)))
  (is (str/includes? (with-out-str (cli/dispatch ["nrepl" "--help"])) "cj nrepl [--port N] [--jvm]")))

(deftest jvm-command-runs-main-with-an-absolute-classpath
  (let [sep java.io.File/pathSeparator]
    (is (= (str/join sep ["/clajent/src" "/m2/nrepl.jar" "/clajent/examples"])
           (nrepl/absolute-classpath "/clajent" (str (str/join sep ["src" "/m2/nrepl.jar" "examples"]) "\n")))))
  (is (= ["clojure" "-Scp" "CP" "-M" "-m" "clajent.cli.nrepl" "--port" "0"] (nrepl/jvm-command "CP" 0))))

(defn- bencode [f]
  (requiring-resolve (symbol (if (System/getProperty "babashka.version") "bencode.core" "nrepl.bencode") f)))

(defn- text [x]
  (cond (bytes? x) (String. ^bytes x "UTF-8")
        (sequential? x) (mapv text x)
        :else x))

(defn- eval-in-session
  "Evaluate each code string in order in one new nREPL session on port. Returns
  the :value of each, or its :err text when it has no value."
  [port codes]
  (with-open [socket (java.net.Socket. "127.0.0.1" (int port))]
    (.setSoTimeout socket 20000)
    (let [in (java.io.PushbackInputStream. (.getInputStream socket))
          out (.getOutputStream socket)
          send! (fn [msg] ((bencode "write-bencode") out msg) (.flush out))
          receive (fn [] (update-vals ((bencode "read-bencode") in) text))
          _ (send! {"op" "clone" "id" "clone"})
          session (get (receive) "new-session")]
      (vec (for [[i code] (map-indexed vector codes)]
             (do (send! {"op" "eval" "id" (str i) "session" session "code" code})
                 (loop [reply {}]
                   (let [m (receive)
                         reply (merge-with str reply (select-keys m ["value" "err"]))]
                     (if (some #{"done"} (get m "status"))
                       (or (get reply "value") (get reply "err"))
                       (recur reply))))))))))

(deftest nrepl-serves-cj-user-and-writes-the-port-file
  (with-directory
    (fn [dir]
      (let [suffix (str/replace (str (random-uuid)) "-" "")
            helper (str "project.nrepl-test-" suffix)]
        (write! dir (str ".cj/src/project/nrepl_test_" suffix ".clj")
                (str "(ns " helper ")\n(defn greet [x] (str \"hi \" x))\n"))
        (recipe! (str dir "/.cj") "greet"
                 (str "(ns cj.project.greet \"Greet.\" {:cj/args [{:name :who :positional true :required true}]}"
                      " (:require [" helper " :as h]))\n(defn -main [{:keys [who]}] (h/greet who))\n"))
        (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
          (in-dir dir
                  (fn []
                    (let [server (nrepl/start! dir {:port 0})
                          port-file (io/file dir ".nrepl-port")]
                      (try
                        (is (= {:host "127.0.0.1" :port-file (.getPath port-file) :ns 'cj.user :cwd dir
                                :runtime (if (System/getProperty "babashka.version") :bb :jvm)}
                               (dissoc server :port)))
                        (is (pos? (:port server)))
                        (is (= (str (:port server)) (slurp port-file)))
                        (let [[_ cwd aliased project recipe error]
                              (eval-in-session (:port server)
                                               ["(in-ns 'cj.user)"
                                                "cwd"
                                                "(fn? git/status)"
                                                (str "((requiring-resolve '" helper "/greet) \"ns\")")
                                                "(run-recipe \"greet\" {:who \"bob\"})"
                                                "(try (run-recipe \"greet\" {}) (catch Exception e (ex-message e)))"])]
                          (is (= (pr-str dir) cwd) "evaluation is in cj.user after in-ns, with cwd bound")
                          (is (= "true" aliased))
                          (is (= "\"hi ns\"" project) "the project source root is on the session's classpath")
                          (is (= "\"hi bob\"" recipe))
                          (is (= "\"Missing required argument WHO\"" error)))
                        (finally (nrepl/stop! server)))
                      (is (not (.exists port-file)))
                      (is (thrown? java.io.IOException (java.net.Socket. "127.0.0.1" (int (:port server))))
                          "the server is stopped"))))
          (testing "stop! leaves a .nrepl-port that names another port"
            (let [server (in-dir dir #(nrepl/start! dir {:port 0}))]
              (spit (io/file dir ".nrepl-port") "1")
              (nrepl/stop! server)
              (is (= "1" (slurp (io/file dir ".nrepl-port")))))))))))
