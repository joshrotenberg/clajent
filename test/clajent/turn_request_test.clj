(ns clajent.turn-request-test
  (:require [clajent.codex-connection-test]
            [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.internal.turn-request :as request]
            [clajent.internal.session :as session]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as codex-turn]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.session-test :as support]
            [clajent.process-test :as fixture]
            [clajent.codex-turn-experimental-test :as experimental-fixture]))

(defrecord Request [prompt])
(defrecord NativeThread [provider id connection-id])
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(defn failure [f] (try (f) nil (catch clojure.lang.ExceptionInfo e [(.getMessage e) (ex-data e)])))
(defmacro with-session [[handle conn cwd provider settings opt-in] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (let [provider# ~provider captured# (atom nil)
           open# (case provider# :claude claude/open! :codex connection/open!)
           req# (cond-> (support/opening provider# ~cwd)
                  (= :codex provider#) (assoc-in [:initialization :params "capabilities" "experimentalApi"] ~opt-in))
           _# (.setExecutable (io/file (:binary req#)) true)
           capture# (fn [opts#] (let [conn# (open# opts#)] (reset! captured# conn#) conn#))
           result# (with-redefs [claude/open! (if (= :claude provider#) capture# claude/open!)
                                connection/open! (if (= :codex provider#) capture# connection/open!)]
                     (session/open! req# 5000))
           ~handle (:handle result#) ~conn @captured#]
       (try
         (is (= :opened (:status result#)) result#)
         (fixture/wait-ready! ~cwd)
         ;; Native replies can precede the writer's local bookkeeping; settle it first.
         (loop [n# 0]
           (when (seq (:pending-writes @(:state ~conn)))
             (when (> n# 400) (throw (ex-info "Fixture writes did not settle" {})))
             (Thread/sleep 5) (recur (inc n#))))
         ~@body
         (finally (when ~handle (session/close! ~handle)))))))
(defn forbid-on
  "f, except that a call on thread throws an AssertionError with message.
  with-redefs changes a var for every thread, and a turn already running on its
  own thread must keep working while the body checks this thread's calls."
  [thread message f]
  (fn [& args]
    (if (identical? thread (Thread/currentThread))
      (throw (AssertionError. ^String message))
      (apply f args))))

(defmacro no-turn-effects [& body]
  `(let [t# (Thread/currentThread)]
     (with-redefs [stdio/claim-messages! (forbid-on t# "No lease" stdio/claim-messages!)
                   stdio/send! (forbid-on t# "No write" stdio/send!)
                   stdio/next-message! (forbid-on t# "No frame consumption" stdio/next-message!)
                   connection/request! (forbid-on t# "No RPC" connection/request!)
                   process/daemon! (forbid-on t# "No worker" process/daemon!)
                   codex-turn/start! (forbid-on t# "No native start" codex-turn/start!)
                   claude-turn/start! (forbid-on t# "No native start" claude-turn/start!)] ~@body)))

(deftest closed-literal-turn-envelope-and-native-domain-boundary
  (doseq [value [{:prompt "λ\n$(literal)"} {:prompt "literal" :provider-options {}}]]
    (is (identical? value (request/validate-envelope! value))))
  (doseq [[value path reason]
          [[nil [] :not-a-map] [(->Request "literal") [] :not-a-map]
           [{} [:prompt] :missing-value] [{:prompt nil} [:prompt] :invalid-value]
           [{:prompt false} [:prompt] :invalid-value] [{:prompt " \n"} [:prompt] :invalid-value]
           [{:prompt "x\u0000y"} [:prompt] :invalid-value]
           [{:prompt "literal" :provider-options nil} [:provider-options] :invalid-value]
           [{:prompt "literal" :provider-options (->Request "x")} [:provider-options] :invalid-value]
           [{:prompt "literal" :thread-id "caller"} [] :unsupported-option]
           [{:prompt "literal" :session-id "caller"} [] :unsupported-option]
           [{:prompt "literal" :input []} [] :unsupported-option]]]
    (is (= {:kind :invalid-input :path path :reason reason} (error #(request/validate-envelope! value)))))
  ;; Provider mapping rejects even an explicit empty Claude option container.
  (is (= {:kind :invalid-input :path [:provider-options] :reason :unsupported-provider-option}
         (error #(request/native-plan :claude nil {:prompt "literal" :provider-options {}})))))

(deftest actual-owned-literal-plans-do-not-change-native-state-or-input
  (doseq [provider [:claude :codex]]
    (with-session [h conn cwd provider {} false]
      (let [before @(:state conn) consumer @(:consumer conn)
            value {:prompt "λ\n$(literal)"}
            p (no-turn-effects (session/turn-plan h value))]
        (is (= :planned (:status p)))
        (is (identical? value (:request p)))
        (is (= provider (:provider p)))
        (is (= (:connection-id before) (:connection-id p)))
        (is (= before @(:state conn)))
        (is (= consumer @(:consumer conn)))
        (if (= provider :claude)
          (do (is (= {:stage :text-turn :prompt (:prompt value)} (:native-options p)))
              (is (nil? (:id @(:session-state conn))))
              (is (zero? (:next-turn @(:session-state conn))))
              (is (not (.exists (io/file cwd "seen.jsonl")))))
          (let [id (:id (.-thread ^clajent.internal.session.OwnedSession h))]
            (is (= (codex-turn/params id (:prompt value)) (get-in p [:native-options :params])))
            (is (= ["initialize" "initialized" "thread/start"]
                   (mapv #(get % "method") (clajent.codex-connection-test/seen cwd))))))
        (is (not (contains? p :turn-id)))
        (is (not (contains? p :session)))))))

(deftest codex-native-typed-overrides-and-experimental-gate-reuse
  (doseq [opt-in [false true]]
    (with-session [h conn cwd :codex {} opt-in]
      (let [before @(:state conn) before-consumer @(:consumer conn)
            stable {:prompt "literal" :provider-options {:model nil :effort "future-effort" :summary "none"
                                                        :output-schema false :disabled-plugin-ids []
                                                        :sandbox-policy {"type" "workspaceWrite" "networkAccess" false}
                                                        :root-turn-id "caller-attribution"}}
            id (:id (.-thread ^clajent.internal.session.OwnedSession h))]
        (no-turn-effects
          (is (= (codex-turn/params id "literal" (:provider-options stable))
                 (get-in (session/turn-plan h stable) [:native-options :params])))
          (doseq [[key value feature] experimental-fixture/cases]
            (let [req {:prompt "literal" :provider-options {key value}}]
              (if opt-in
                (is (= (codex-turn/params id "literal" {key value})
                       (get-in (session/turn-plan h req) [:native-options :params])))
                (is (= {:kind :invalid-input :path [:provider-options key] :reason :experimental-api-required :feature feature}
                       (error #(session/turn-plan h req)))))
              (is (= (codex-turn/params id "literal" {key nil})
                     (get-in (session/turn-plan h (assoc req :provider-options {key nil})) [:native-options :params])))))
          (is (= [:provider-options :summary]
                 (:path (error #(session/turn-plan h {:prompt "literal" :provider-options {:summary "future"}})))))
          (let [secret (apply str (repeat 10000 "private"))
                e (error #(session/turn-plan h {:prompt "literal" :provider-options {secret secret}}))]
            (is (= [:provider-options :unknown-key] (:path e)))
            (is (< (count (pr-str e)) 250))
            (is (not (.contains (pr-str e) secret)))))
        (is (= before @(:state conn)))
        (is (= before-consumer @(:consumer conn)))
        (is (= opt-in (:experimental-api? @(:state conn))))))))

(deftest shared-pure-guards-preserve-native-domain-messages-and-error-data
  (is (nil? (stdio/validate-message-consumer! {:phase :ready} {:owner nil :pollers 0})))
  (is (= ["Connection is not ready" {:kind :invalid-input :reason :connection-not-ready}]
         (failure #(stdio/validate-message-consumer! {:phase :open} {:pollers 0}))))
  (is (= ["Connection message stream already in use" {:kind :busy :reason :message-consumer}]
         (failure #(stdio/validate-message-consumer! {:phase :ready} {:owner (Object.) :pollers 0}))))
  (is (nil? (experimental/validate-turn-state! {:closed? true} nil)))
  (is (= ["Turn connection is not ready" {:kind :invalid-input :reason :connection-not-ready}]
         (failure #(experimental/validate-turn-state! {:phase :open} {:path [:permissions] :feature "turn/start.permissions"}))))
  (is (= ["Experimental turn setting requires explicit capability"
          {:kind :invalid-input :transport :codex-app-server :reason :experimental-api-required :path [:permissions] :feature "turn/start.permissions"}]
         (failure #(experimental/validate-turn-state! {:phase :ready} {:path [:permissions] :feature "turn/start.permissions"}))))
  (is (nil? (thread/validate-owned! "owner" (->NativeThread :codex "019b1e96-6935-7a02-a61e-325504b0b832" "owner"))))
  (is (= ["Owned thread required" {:kind :invalid-input}]
         (failure #(thread/validate-owned! "owner" {:provider :codex :id "019b1e96-6935-7a02-a61e-325504b0b832" :connection-id "foreign"}))))
  (is (= ["Raw writes are still pending" {:kind :busy :reason :pending-writes}]
         (failure #(claude-turn/validate-write-state! {:pending-writes {1 (Object.)}})))))

(deftest availability-and-foreign-owned-thread-errors-never-admit
  (with-session [h conn cwd :codex {} false]
    (let [req {:prompt "literal"} original @(:consumer conn)
          foreign (session/->OwnedSession conn (.-plan ^clajent.internal.session.OwnedSession h)
                                          {:provider :codex :id "019b1e96-6935-7a02-a61e-325504b0b832" :connection-id "foreign"} 5000
                                          (.-turns ^clajent.internal.session.OwnedSession h))]
      (no-turn-effects
        (is (= {:kind :invalid-input :path [:session] :reason :thread-not-owned}
               (error #(session/turn-plan foreign req))))
        (doseq [consumer [{:owner (Object.) :pollers 0} {:owner nil :pollers 1}]]
          (reset! (:consumer conn) consumer)
          (is (= {:kind :busy :path [:session] :reason :message-consumer} (error #(session/turn-plan h req))))
          (is (= consumer @(:consumer conn))))
        (reset! (:consumer conn) original))
      (session/close! h)
      (no-turn-effects
        (is (= {:kind :invalid-input :path [:session] :reason :connection-not-ready}
               (error #(session/turn-plan h req)))))))
  (with-session [h conn cwd :claude {} false]
    (let [state @(:state conn) controls @(:controls conn)]
      (try
        (no-turn-effects
          (swap! (:state conn) assoc :pending-writes {42 {:private "value"}})
          (is (= {:kind :busy :path [:session] :reason :pending-writes}
                 (error #(session/turn-plan h {:prompt "literal"}))))
          (reset! (:state conn) state)
          (swap! (:controls conn) assoc :uncertain? true)
          (is (= {:kind :busy :path [:session] :reason :interrupt-uncertain}
                 (error #(session/turn-plan h {:prompt "literal"}))))
          (is (nil? (:owner @(:consumer conn)))))
        (finally (reset! (:state conn) state) (reset! (:controls conn) controls))))))

(deftest wrong-handles-reject-before-native-read-or-shape-validation
  (with-redefs [stdio/snapshot (fn [& _] (throw (AssertionError. "No read")))]
    (doseq [h [nil {} {:provider :claude}]]
      (is (= {:kind :invalid-input :path [:handle] :reason :invalid-value}
             (error #(session/turn-plan h nil)))))))
