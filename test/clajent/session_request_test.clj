(ns clajent.session-request-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.internal.session-request :as session]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]))
(def cwd "/path-not-required-to-exist/../literal workspace")
(defrecord Request [provider cwd])
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(deftest closed-envelope-no-coercion-and-absence
  (doseq [request [{:provider :claude :cwd cwd} {:provider :codex :cwd cwd :provider-options {}}]]
    (is (identical? request (session/validate-envelope! request)))
    (is (= request (:request (session/plan request)))))
  (doseq [[request path reason]
          [[nil [] :not-a-map] [(->Request :claude cwd) [] :not-a-map]
           [{} [:provider] :missing-value] [{:provider :claude} [:cwd] :missing-value]
           [{:provider "claude" :cwd cwd} [:provider] :invalid-value]
           [{:provider :claude :cwd "relative"} [:cwd] :invalid-value]
           [{:provider :claude :cwd "/a\u0000b"} [:cwd] :invalid-value]
           [{:provider :codex :cwd cwd :provider-options nil} [:provider-options] :invalid-value]
           [{:provider :codex :cwd cwd :provider-options (->Request :claude cwd)} [:provider-options] :invalid-value]
           [{:provider :claude :cwd cwd :prompt "not-an-opening-option"} [] :unsupported-option]]]
    (is (= {:kind :invalid-input :path path :reason reason} (error #(session/plan request))))))
(deftest exact-native-stage-and-owned-process-plan
  (let [claude-opts {:tools [] :strict-mcp-config false :no-session-persistence false :permission-prompts? false}
        a (session/plan {:provider :claude :cwd cwd :provider-options claude-opts})
        config {"future" {"literal" [false nil "λ"]}}
        codex-opts {:ephemeral false :approval-policy "never" :config config}
        b (session/plan {:provider :codex :cwd cwd :provider-options codex-opts})]
    (is (= :planned (:status a)))
    (is (= :claude-duplex (:transport a)))
    (is (= :launch (get-in a [:native-options :stage])))
    (is (= (claude/argv claude-opts) (get-in a [:process :argv])))
    (is (= claude-opts (get-in a [:request :provider-options])))
    (is (= cwd (get-in a [:process :cwd])))
    (is (= :codex-app-server (:transport b)))
    (is (= ["app-server" "--listen" "stdio://"] (get-in b [:process :argv])))
    (is (= :thread-start (get-in b [:native-options :stage])))
    (is (= (thread/params (assoc codex-opts :cwd cwd)) (get-in b [:native-options :params])))
    (is (= config (get-in b [:native-options :params "config"])))
    (is (false? (get-in b [:native-options :params "ephemeral"])))
    (is (not (contains? b :session)))
    (is (not (contains? b :initialized?)))))
(deftest delegated-native-domains-and-bounded-prefixed-errors
  (doseq [provider [:claude :codex] key [:binary :cwd :argv]]
    (is (= :owned-option (:reason (error #(session/plan {:provider provider :cwd cwd :provider-options {key "x"}}))))))
  (is (= [:provider-options :model] (:path (error #(session/plan {:provider :claude :cwd cwd :provider-options {:model nil}})))))
  (is (= [:provider-options :ephemeral] (:path (error #(session/plan {:provider :codex :cwd cwd :provider-options {:ephemeral nil}})))))
  (let [secret (apply str (repeat 10000 "private"))
        e (error #(session/plan {:provider :codex :cwd cwd :provider-options {secret secret}}))]
    (is (= [:provider-options :unknown-key] (:path e)))
    (is (< (count (pr-str e)) 250))
    (is (not (.contains (pr-str e) secret)))))
(deftest valid-and-invalid-plans-cannot-launch-write-or-create-workers
  (with-redefs [claude/open! (fn [& _] (throw (AssertionError. "No launch")))
                codex/open! (fn [& _] (throw (AssertionError. "No launch")))
                thread/start! (fn [& _] (throw (AssertionError. "No RPC")))
                stdio/open! (fn [& _] (throw (AssertionError. "No launch")))
                stdio/send! (fn [& _] (throw (AssertionError. "No write")))
                process/daemon! (fn [& _] (throw (AssertionError. "No worker")))]
    (doseq [provider [:claude :codex]]
      (is (= :planned (:status (session/plan {:provider provider :cwd cwd}))))
      (is (= :invalid-input (:kind (error #(session/plan {:provider provider :cwd cwd :provider-options {:model nil}}))))))))

(deftest explicit-initialization-intent-is-exact-and-not-negotiation
  (let [client {"clientInfo" {"name" "" "version" "\u0000"}}
        extension {"future" [false nil "literal"]}]
    (doseq [caps [::absent nil {} {"experimentalApi" false} {"experimentalApi" true "extension" extension}]]
      (let [params (cond-> (assoc client "future" extension)
                     (not= ::absent caps) (assoc "capabilities" caps))
            intent {:params params :timeout-ms 1234}
            request {:provider :codex :cwd cwd :initialization intent}
            plan (session/plan request)]
        (is (identical? request (:request plan)))
        (is (identical? params (get-in plan [:initialization :params])))
        (is (= (assoc intent :stage :initialize) (:initialization plan)))
        (is (not (contains? plan :initialized?)))
        (is (not (contains? plan :experimental-api?)))))
    (is (not (contains? (session/plan {:provider :codex :cwd cwd}) :initialization)))
    (is (= :unsupported-provider-option
           (:reason (error #(session/plan {:provider :claude :cwd cwd
                                           :initialization {:params client :timeout-ms 1000}})))))))

(deftest initialization-errors-are-bounded-before-any-effects
  (let [request {:provider :codex :cwd cwd}
        client {"clientInfo" {"name" "x" "version" "1"}}
        init {:params client :timeout-ms 1000}
        huge (apply str (repeat 10000 "private"))]
    (with-redefs [claude/open! (fn [& _] (throw (AssertionError. "No launch")))
                  codex/open! (fn [& _] (throw (AssertionError. "No launch")))
                  codex/initialize! (fn [& _] (throw (AssertionError. "No state mutation")))
                  codex/request! (fn [& _] (throw (AssertionError. "No RPC")))
                  stdio/send! (fn [& _] (throw (AssertionError. "No write")))
                  process/daemon! (fn [& _] (throw (AssertionError. "No worker")))]
      (is (= :planned (:status (session/plan (assoc request :initialization init)))))
      (doseq [[intent path reason]
              [[nil [:initialization] :not-a-map]
               [{} [:initialization :params] :missing-value]
               [{:params client} [:initialization :timeout-ms] :missing-value]
               [(assoc init :params nil) [:initialization :params] :invalid-value]
               [(assoc init :params (->Request :claude cwd)) [:initialization :params] :invalid-value]
               [(assoc init :timeout-ms false) [:initialization :timeout-ms] :invalid-value]
               [(assoc init :timeout-ms 0) [:initialization :timeout-ms] :invalid-value]
               [(assoc init :timeout-ms (inc (bigint Integer/MAX_VALUE))) [:initialization :timeout-ms] :invalid-value]
               [(assoc init huge huge) [:initialization] :unsupported-option]
               [(assoc init :params {}) [:initialization :params] :invalid-native-options]
               [(assoc init :params (assoc client "capabilities" {"experimentalApi" nil}))
                [:initialization :params] :experimental-capability]]]
        (let [e (error #(session/plan (assoc request :initialization intent)))]
          (is (= {:kind :invalid-input :path path :reason reason} e))
          (is (< (count (pr-str e)) 250))
          (is (not (.contains (pr-str e) huge))))))))

(def init-intent {:params {"clientInfo" {"name" "clajent-fixture" "version" "0.0"}
                          "capabilities" {"experimentalApi" false}}
                  :timeout-ms 23})
(deftest explicit-binary-is-one-literal-command-with-owned-arguments
  (doseq [provider [:claude :codex]
          binary ["future-provider" "./relative wrapper" "/missing/../literal λ" "~/not-expanded" " wrapper --literal "]]
    (let [request {:provider provider :cwd cwd :binary binary}
          p (session/plan request)
          legacy (session/plan (dissoc request :binary))]
      (is (identical? request (:request p)))
      (is (= binary (get-in p [:process :binary])))
      (is (= (name provider) (get-in legacy [:process :binary])))
      (is (= (:native-options legacy) (:native-options p)))
      (is (= (get-in legacy [:process :argv]) (get-in p [:process :argv])))))
  (doseq [provider [:claude :codex] binary [nil false [] {} "" " \n\t" "x\u0000y"]]
    (is (= {:kind :invalid-input :path [:binary] :reason :invalid-value}
           (error #(session/plan {:provider provider :cwd cwd :binary binary})))))
  (doseq [provider [:claude :codex] key [:binary :cwd :argv]]
    (is (= :owned-option
           (:reason (error #(session/plan {:provider provider :cwd cwd :binary "common"
                                           :provider-options {key "native-override"}})))))))

(deftest thread-wait-is-local-separate-and-explicit-before-opening
  (doseq [wait [1 89N Integer/MAX_VALUE]]
    (let [request {:provider :codex :cwd cwd :initialization init-intent :thread-timeout-ms wait}
          p (session/open-plan request)]
      (is (= :planned (:status p)))
      (is (identical? request (:request p)))
      (is (= wait (get-in p [:native-options :timeout-ms])))
      (is (= 23 (get-in p [:initialization :timeout-ms])))
      (is (= {"cwd" cwd} (get-in p [:native-options :params])))
      (is (= :thread-start (get-in p [:native-options :stage])))
      (is (not (contains? p :ready?)))))
  ;; Partial plans remain inspectable; only open-plan requires complete Codex intent.
  (doseq [[request path] [[{:provider :codex :cwd cwd} [:initialization]]
                        [{:provider :codex :cwd cwd :thread-timeout-ms 7} [:initialization]]
                        [{:provider :codex :cwd cwd :initialization init-intent} [:thread-timeout-ms]]]]
    (is (= :planned (:status (session/plan request))))
    (is (= {:kind :invalid-input :path path :reason :missing-value}
           (error #(session/open-plan request)))))
  (let [request {:provider :claude :cwd cwd}]
    (is (= (session/plan request) (session/open-plan request))))
  (is (not (contains? (:native-options (session/plan {:provider :codex :cwd cwd})) :timeout-ms)))
  (doseq [wait [nil false "1" 0 -1 1.0 (inc (bigint Integer/MAX_VALUE))]]
    (is (= {:kind :invalid-input :path [:thread-timeout-ms] :reason :invalid-value}
           (error #(session/plan {:provider :codex :cwd cwd :thread-timeout-ms wait})))))
  (is (= {:kind :invalid-input :path [:thread-timeout-ms] :reason :unsupported-provider-option}
         (error #(session/plan {:provider :claude :cwd cwd :thread-timeout-ms 1})))))

(deftest complete-and-partial-opening-plans-cannot-resolve-launch-or-mutate
  (with-redefs [claude/open! (fn [& _] (throw (AssertionError. "No launch")))
                codex/open! (fn [& _] (throw (AssertionError. "No launch")))
                codex/initialize! (fn [& _] (throw (AssertionError. "No mutation")))
                thread/start! (fn [& _] (throw (AssertionError. "No thread")))
                stdio/open! (fn [& _] (throw (AssertionError. "No launch")))
                stdio/send! (fn [& _] (throw (AssertionError. "No write")))
                process/daemon! (fn [& _] (throw (AssertionError. "No worker")))
                clojure.core/slurp (fn [& _] (throw (AssertionError. "No file reads")))]
    (doseq [request [{:provider :claude :cwd cwd :binary " ./missing --literal "}
                    {:provider :codex :cwd cwd :binary "./missing"
                     :initialization init-intent :thread-timeout-ms 31}]]
      (is (= :planned (:status (session/open-plan request))))
      (is (= :invalid-input (:kind (error #(session/open-plan (assoc request :binary nil)))))))
    (is (= [:initialization] (:path (error #(session/open-plan {:provider :codex :cwd cwd :binary "missing"})))))
    (is (= [:thread-timeout-ms]
           (:path (error #(session/open-plan {:provider :codex :cwd cwd :initialization init-intent})))))))
