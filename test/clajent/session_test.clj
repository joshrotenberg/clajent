(ns clajent.session-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clajent.internal.session :as session]
            [clajent.internal.session-request :as request]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as codex-peer]
            [clajent.claude-duplex-test :as claude-peer]))

(defn opening [provider cwd]
  (cond-> {:provider provider :cwd cwd
           :binary (case provider :claude claude-peer/binary :codex codex-peer/binary)
           :provider-options (case provider :claude {:tools [] :permission-prompts? false}
                                   :codex {:ephemeral false :approval-policy "never"})}
    (= provider :codex) (assoc :initialization {:params (assoc codex-peer/client "capabilities"
                                                             {"experimentalApi" false "future" [nil false "λ"]})
                                               :timeout-ms 2000}
                              :thread-timeout-ms 2000)))
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest real-owned-opening-and-repeatable-stopped-child-closure
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {}]
      (let [req (opening provider cwd)
            _ (.setExecutable (io/file (:binary req)) true)
            r (session/open! req 5000)]
        (try
          (is (= :opened (:status r)) r)
          (fixture/wait-ready! cwd)
          (let [facts (:opening-facts r)]
            (is (= provider (:provider facts)))
            (is (= (case provider :claude :claude-duplex :codex :codex-app-server) (:transport facts)))
            (is (= :ready (get-in facts [:connection :phase])))
            (is (true? (get-in facts [:connection :alive?])))
            (is (= (Long/parseLong (slurp (io/file cwd "pid"))) (get-in facts [:connection :pid])))
            (is (not (str/includes? (pr-str (:handle r)) "clientInfo")))
            (is (not (contains? facts :session)))
            (if (= provider :codex)
              (let [frames (codex-peer/seen cwd)]
                (is (= :completed (:initialization facts)))
                (is (= :created (get-in facts [:thread :status])))
                (is (= "019b1e96-6935-7a02-a61e-325504b0b832" (get-in facts [:thread :id])))
                (is (= (get-in facts [:connection :connection-id]) (get-in facts [:thread :connection-id])))
                (is (= ["initialize" "initialized" "thread/start"] (mapv #(get % "method") frames)))
                (is (= (get-in req [:initialization :params]) (get (first frames) "params")))
                (is (= (get-in (request/plan req) [:native-options :params]) (get (last frames) "params")))
                (is (not (contains? (get (last frames) "params") "timeout-ms"))))
              (do (is (not (contains? facts :initialization)))
                  (is (not (contains? facts :thread)))
                  (is (= (get-in (request/plan req) [:process :argv])
                         (json/read-str (slurp (io/file cwd "argv.json")))))
                  (is (not (.exists (io/file cwd "seen.jsonl")))))))
          (let [closed (session/close! (:handle r))]
            (is (= :closed (:status closed)) closed)
            (is (false? (get-in closed [:connection :alive?])))
            (is (integer? (get-in closed [:connection :exit-code])))
            (is (false? (fixture/fixture-alive? cwd)))
            (is (= closed (session/close! (:handle r)))))
          (finally (when-let [h (:handle r)] (session/close! h))))))))

(deftest invalid-and-incomplete-opening-intent-never-launches
  (with-redefs [claude/open! (fn [& _] (throw (AssertionError. "No launch")))
                codex/open! (fn [& _] (throw (AssertionError. "No launch")))]
    (doseq [wait [nil false 0 -1 1.0 (inc (bigint Integer/MAX_VALUE))]]
      (is (= {:kind :invalid-input :path [:cleanup-timeout-ms] :reason :invalid-value}
             (error #(session/open! {:provider :claude :cwd "/tmp"} wait)))))
    (doseq [[req path] [[{:provider :codex :cwd "/tmp"} [:initialization]]
                       [{:provider :codex :cwd "/tmp" :thread-timeout-ms 1} [:initialization]]
                       [{:provider :claude :cwd "/tmp" :binary nil} [:binary]]
                       [{:provider :claude :cwd "/tmp" :thread-timeout-ms 1} [:thread-timeout-ms]]]]
      (is (= path (:path (error #(session/open! req 5000)))))))
  (with-redefs [stdio/close! (fn [& _] (throw (AssertionError. "No close")))]
    (doseq [value [nil {} {:status :opened}]]
      (is (= {:kind :invalid-input :path [:handle] :reason :invalid-value}
             (error #(session/close! value)))))))

(deftest launch-failure-has-no-owned-resource-or-raw-path-diagnostics
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {}]
      (let [req (assoc (opening provider cwd) :binary (str cwd "/missing-executable"))
            r (session/open! req 5000)]
        (is (= :failed (:status r)))
        (is (= :launch (:stage r)))
        (is (= :executable (get-in r [:error :kind])))
        (is (= :not-started (get-in r [:cleanup :status])))
        (is (not (contains? r :handle)))
        (is (not (str/includes? (pr-str r) cwd)))
        (is (not (.exists (io/file cwd "pid"))))))))

(deftest setup-rejection-timeout-or-invalid-reply-stops-owned-child-without-retry
  (doseq [[settings stage kind reason methods]
          [[{"mode" "init-error"} :initialize :rpc :initialize-error ["initialize"]]
           [{"mode" "hang-init"} :initialize :timeout :initialize-wait ["initialize"]]
           [{"thread_cases" [{"mode" "rpc-error"}]} :thread-start :rpc :thread-start-rejected ["initialize" "initialized" "thread/start"]]
           [{"thread_cases" [{"id" "private-not-a-uuid"}]} :thread-start :protocol :invalid-thread-id ["initialize" "initialized" "thread/start"]]
           [{"thread_cases" [{"mode" "missing-id"}]} :thread-start :protocol :invalid-thread-id ["initialize" "initialized" "thread/start"]]
           [{"thread_cases" [{"mode" "hang"}]} :thread-start :timeout :thread-start-wait ["initialize" "initialized" "thread/start"]]
           [{"thread_cases" [{"mode" "eof"}]} :thread-start :transport :eof ["initialize" "initialized" "thread/start"]]]]
    (fixture/with-fixture [cwd settings]
      (let [req (-> (opening :codex cwd)
                    (assoc-in [:initialization :timeout-ms] 300)
                    (assoc :thread-timeout-ms 300))
            _ (.setExecutable (io/file (:binary req)) true)
            r (session/open! req 5000)]
        (is (= :failed (:status r)) r)
        (is (= stage (:stage r)))
        (is (= kind (get-in r [:error :kind])))
        (is (= reason (get-in r [:error :reason])))
        (is (= :closed (get-in r [:cleanup :status])))
        (is (false? (get-in r [:cleanup :connection :alive?])))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= methods (mapv #(get % "method") (codex-peer/seen cwd))))
        (is (not (contains? r :handle)))
        (is (< (count (pr-str r)) 650))
        (is (not (str/includes? (pr-str r) "private-not-a-uuid")))
        (when (= kind :rpc) (is (integer? (get-in r [:error :rpc-code]))))))))

(deftest serialization-failure-after-launch-is-sanitized-and-reaped
  (fixture/with-fixture [cwd {}]
    (let [req (assoc-in (opening :codex cwd) [:initialization :params "opaque"] (Object.))
          _ (.setExecutable (io/file (:binary req)) true)
          r (session/open! req 5000)]
      (is (= :failed (:status r)))
      (is (= :initialize (:stage r)))
      (is (= :serialization (get-in r [:error :reason])))
      (is (= :closed (get-in r [:cleanup :status])))
      (is (false? (get-in r [:cleanup :connection :alive?])))
      (is (not (.exists (io/file cwd "seen.jsonl")))))))

(deftest missing-cleanup-settlement-cannot-claim-closed
  (fixture/with-fixture [cwd {}]
    (let [open claude/open! captured (atom nil) pending (promise)
          _ (.setExecutable (io/file claude-peer/binary) true)
          r (with-redefs [claude/open! (fn [opts]
                                        (let [conn (open opts)] (reset! captured conn) (assoc conn :done pending)))]
              (session/open! (opening :claude cwd) 1))]
      (try
        (is (= :opened (:status r)))
        (fixture/wait-ready! cwd)
        (is (= :timeout (:status (session/close! (:handle r)))))
        ;; The native child's actual supervisor remains independently observed.
        (is (= :closed (:phase (deref (:done @captured) 5000 ::stuck))))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= :timeout (:status (session/close! (:handle r)))))
        (finally (stdio/close! @captured) (deref (:done @captured) 5000 nil))))))

(deftest native-exception-data-never-leaks-through-common-failure
  (let [secret (apply str (repeat 10000 "private"))]
    (with-redefs [codex/open! (fn [& _] (throw (ex-info secret {:kind secret :reason (keyword secret)
                                                             :rpc-error {"code" (inc (bigint Integer/MAX_VALUE))
                                                                         "message" secret "data" secret}
                                                             :handle (Object.) :request secret})))]
      (let [r (session/open! (opening :codex "/tmp") 5000)]
        (is (= {:status :failed :stage :launch
                :error {:kind :transport :transport :codex-app-server :reason :setup}
                :cleanup {:status :unavailable}} r))
        (is (not (str/includes? (pr-str r) secret)))))))
