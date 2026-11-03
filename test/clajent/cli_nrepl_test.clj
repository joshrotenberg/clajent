(ns clajent.cli-nrepl-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir recipe!]]
            [clajent.cli.api :as api]
            [clajent.cli.nrepl :as nrepl]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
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
  "Call f with a directory holding recipes echo, failing and unloadable, as the
  working directory, with an empty user layer."
  [f]
  (with-directory
    (fn [dir]
      (recipe! (str dir "/.cj") "echo" echo-recipe)
      (recipe! (str dir "/.cj") "failing" "(ns cj.project.failing \"Fail.\")\n(defn -main [& _] {:status :failed})\n")
      (recipe! (str dir "/.cj") "unloadable"
               (str "(ns cj.project.unloadable \"Never loaded on bad args.\" {:cj/args [{:name :n :type :int :required true}]})\n"
                    "(throw (ex-info \"loaded\" {:kind :loaded}))\n"))
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (in-dir dir #(f dir))))))

(deftest recipe-args-writes-cj-run-arguments
  (is (= #{"--pr=42" "--tier=strong" "--flag=false" "--tags=a" "--tags=b" "--kind=x/y"}
         (set (api/recipe-args {:pr 42 :tier :strong :flag false :tags ["a" "b"] :kind :x/y :skipped nil}))))
  (is (= ["--q=a=b" "--q=--x"] (api/recipe-args {:q ["a=b" "--x"]})))
  (is (= ["--durable" "--pr=42"] (api/recipe-args {:pr 42 :durable true})) ":durable true is the bare --durable flag")
  (is (= ["--pr=42"] (api/recipe-args {:pr 42 :durable false})))
  (is (= ["1" "--flag" "2"] (api/recipe-args ["1" "--flag" 2])))
  (is (= [] (api/recipe-args nil)))
  (is (= :invalid-input (:kind (second (failure #(api/recipe-args "review-pr 42"))))))
  (testing "a value that is not text, a number, a keyword or a boolean names its argument"
    (doseq [v [#{"a" "b"} {:a 1} inc ["a" {:b 1}]]]
      (let [[message data] (failure #(api/recipe-args {:tags v}))]
        (is (= {:kind :invalid-input :argument :tags} (select-keys data [:kind :argument])) (pr-str v))
        (is (str/starts-with? (str message) "--tags must be") (pr-str v))))
    (is (= :invalid-input (:kind (second (failure #(api/recipe-args ["1" {:a 1}]))))))))

(deftest run-recipe-matches-cj-run
  (with-project
    (fn [dir]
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
      (testing "arguments are checked before the recipe is loaded, as cj run does"
        (let [expected (failure #(cli/dispatch ["run" "unloadable"]))]
          (is (= :invalid-input (:kind (second expected))))
          (is (= expected (failure #(api/run-recipe "unloadable" {}))))))
      (testing "an unknown recipe is cj run's error, before its arguments are read"
        (let [expected (failure #(cli/dispatch ["run" "nonesuch"]))]
          (is (= :not-found (:kind (second expected))))
          (is (= expected (failure #(api/run-recipe "nonesuch"))))
          (is (= expected (failure #(api/run-recipe "nonesuch" "x"))))))
      (testing "the tier is cj run's: :cj/tier, then :recipes NAME :tier in config, then --tier"
        (let [cj-run #(edn/read-string (with-out-str (cli/dispatch (into ["run" "echo" "1"] %))))]
          (is (= :default (:tier (api/run-recipe "echo" {:n 1}))))
          (is (= (cj-run []) (api/run-recipe "echo" {:n 1})))
          (write! dir ".cj/cj.edn" "{:recipes {echo {:tier :fast}}}")
          (is (= :fast (:tier (api/run-recipe "echo" {:n 1}))))
          (is (= (cj-run []) (api/run-recipe "echo" {:n 1})))
          (is (= (cj-run ["--tier" "strong"]) (api/run-recipe "echo" {:n 1 :tier :strong})))))
      (testing "a failed result is returned"
        (is (= {:status :failed} (api/run-recipe "failing"))))
      (testing "an edited recipe runs as edited on the next call"
        (recipe! (str dir "/.cj") "edited" "(ns cj.project.edited \"Edited.\")\n(defn -main [& _] 1)\n")
        (is (= 1 (api/run-recipe "edited")))
        (recipe! (str dir "/.cj") "edited" "(ns cj.project.edited \"Edited.\")\n(defn -main [& _] 2)\n")
        (is (= 2 (api/run-recipe "edited")))))))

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
                        (is (= (:port server) (.getLocalPort ^java.net.ServerSocket (::nrepl/socket (meta server)))))
                        (is (not (.isClosed ^java.net.ServerSocket (::nrepl/socket (meta server)))))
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
                      ;; Not a refused connect: once the port is free another
                      ;; process, such as a concurrent run of this test, can bind it.
                      (is (.isClosed ^java.net.ServerSocket (::nrepl/socket (meta server)))
                          "the server is stopped"))))
          (testing "stop! leaves a .nrepl-port that names another port"
            (let [server (in-dir dir #(nrepl/start! dir {:port 0}))]
              (spit (io/file dir ".nrepl-port") "1")
              (nrepl/stop! server)
              (is (= "1" (slurp (io/file dir ".nrepl-port")))))))))))

(deftest a-source-root-made-after-start-reaches-every-session
  (with-directory
    (fn [dir]
      (let [suffix (str/replace (str (random-uuid)) "-" "")
            a (str "project.late-a-" suffix)
            b (str "project.late-b-" suffix)]
        (recipe! (str dir "/.cj") "late"
                 (str "(ns cj.project.late \"Late.\" (:require [" a " :as a]))\n(defn -main [& _] (a/greet))\n"))
        (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
          (in-dir dir
                  (fn []
                    (let [server (nrepl/start! dir {:port 0})]
                      (try
                        (write! dir (str ".cj/src/project/late_a_" suffix ".clj") (str "(ns " a ")\n(defn greet [] \"a\")\n"))
                        (write! dir (str ".cj/src/project/late_b_" suffix ".clj") (str "(ns " b ")\n(defn greet [] \"b\")\n"))
                        (is (= ["\"a\""] (eval-in-session (:port server) ["(clajent.cli.api/run-recipe \"late\")"])))
                        (is (= ["\"b\""] (eval-in-session (:port server) [(str "((requiring-resolve '" b "/greet))")]))
                            "a second session loads another namespace from the new root")
                        (finally (nrepl/stop! server)))))))))))

(deftest start-replaces-an-existing-port-file-and-stop-puts-it-back
  (with-directory
    (fn [dir]
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (in-dir dir
                (fn []
                  (let [port-file (io/file dir ".nrepl-port")
                        err (java.io.StringWriter.)]
                    (spit port-file "4242")
                    (let [server (binding [*err* err] (nrepl/start! dir {:port 0}))]
                      (try
                        (is (= (str (:port server)) (slurp port-file)))
                        (is (str/includes? (str err) "cj: .nrepl-port named port 4242;"))
                        (finally (nrepl/stop! server))))
                    (is (= "4242" (slurp port-file)) "stop! writes back the file it replaced"))))))))

(deftest start-stops-the-server-when-the-port-file-cannot-be-written
  (with-directory
    (fn [dir]
      (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))]
        (in-dir dir
                (fn []
                  (.mkdirs (io/file dir ".nrepl-port"))
                  ;; Port 0, and the server's own socket rather than a refused
                  ;; connect: a fixed free port can be taken by another process
                  ;; before start! binds it or after the server stops.
                  (let [start-var (ns-resolve 'clajent.cli.nrepl 'start-server)
                        original @start-var
                        started (atom nil)]
                    (with-redefs-fn {start-var (fn [port] (reset! started (original port)))}
                      #(is (thrown? java.io.IOException (nrepl/start! dir {:port 0}))))
                    (is (some? @started) "start! opened a server before the write failed")
                    (let [[_ _ socket] @started]
                      (is (instance? java.net.ServerSocket socket))
                      (is (.isClosed ^java.net.ServerSocket socket) "the server is stopped")))))))))

(deftest exec-jvm-reports-what-it-is-missing
  (with-directory
    (fn [dir]
      (testing "a source root without deps.edn, or whose deps.edn has no :nrepl alias"
        (with-redefs [skills/source-root (constantly (io/file dir))]
          (is (= :not-found (:kind (second (failure #(nrepl/exec-jvm! {:port 0}))))))
          (write! dir "deps.edn" "{:paths [\"src\"] :aliases {:test {}}}")
          (is (= :not-found (:kind (second (failure #(nrepl/exec-jvm! {:port 0}))))))))
      (testing "the classpath comes from clojure -Srepro in the source root"
        (let [calls (atom [])]
          (with-redefs [shell/sh (fn [& args] (swap! calls conj args) {:exit 1 :out "" :err ""})]
            (failure #(nrepl/exec-jvm! {:port 0}))
            (is (= [["clojure" "-Srepro" "-Spath" "-M:nrepl" :dir (str (skills/source-root))]] @calls)))))
      (testing "no clojure command"
        (with-redefs [shell/sh (fn [& _] (throw (java.io.IOException. "clojure: not found")))]
          (let [[message data] (failure #(nrepl/exec-jvm! {:port 0}))]
            (is (str/includes? message "clojure command"))
            (is (= :not-found (:kind data)))
            (is (:hint data)))))
      (testing "clojure -Spath fails"
        (with-redefs [shell/sh (fn [& _] {:exit 1 :out "" :err "Error building classpath\n"})]
          (is (= {:kind :failed :exit 1 :err "Error building classpath"}
                 (select-keys (second (failure #(nrepl/exec-jvm! {:port 0}))) [:kind :exit :err]))))))))

(deftest cj-nrepl-prints-only-edn-and-removes-its-port-file-on-sigterm
  (with-directory
    (fn [dir]
      (let [out-file (io/file dir "stdout.txt")
            err-file (io/file dir "stderr.txt")
            process (-> (ProcessBuilder. ^java.util.List [(.getCanonicalPath (io/file "bin/cj")) "nrepl"])
                        (.directory (io/file dir))
                        (.redirectOutput out-file)
                        (.redirectError err-file)
                        (.start))
            port-file (io/file dir ".nrepl-port")
            read-port #(when (.exists port-file) (parse-long (str/trim (slurp port-file))))
            deadline (+ (System/currentTimeMillis) 120000)]
        (try
          (while (and (not (read-port)) (.isAlive process) (< (System/currentTimeMillis) deadline))
            (Thread/sleep 100))
          (is (read-port) (str "stderr: " (slurp err-file)))
          (when-let [port (read-port)]
            (let [[sum _ cwd] (eval-in-session port ["(+ 1 2)" "(in-ns 'cj.user)" "cwd"])]
              (is (= "3" sum))
              (is (= (pr-str dir) cwd)))
            (.destroy process)
            (is (.waitFor process 60 java.util.concurrent.TimeUnit/SECONDS) "SIGTERM stops it")
            (is (not (.exists port-file)) "the shutdown hook removes .nrepl-port")
            (let [r (java.io.PushbackReader. (io/reader out-file))]
              (is (= {:port port :host "127.0.0.1" :port-file (.getPath port-file) :ns 'cj.user :cwd dir :runtime :bb}
                     (edn/read r)))
              (is (= ::eof (edn/read {:eof ::eof} r)) "stdout holds nothing but the map")))
          (finally (.destroyForcibly process)))))))
