(ns clajent.context-test
  (:require [clajent.context :as context] [clajent.internal.toolkit :as t]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]
           [java.util Locale]))

(defn record-file [root scope id] (io/file root "scopes" scope "@records" (str id ".edn")))
(defn put-raw! [root scope id text]
  (let [file (record-file root scope id)]
    (io/make-parents file) (spit file text :encoding "UTF-8") file))
(defn observation [& [options]] (context/record (merge {:scope "project/a" :text "source λ 🦀"} options)))
(defn failed? [f] (try (f) false (catch Exception _ true)))
(defn value-or-error [f] (try (f) (catch Exception e {:error (ex-data e)})))

(deftest nested-scope-names-cannot-occupy-another-scopes-storage
  (doseq [nested-first? [true false]]
    (with-directory
      (fn [root]
        (let [cfg (context/store {:root root}) parent (observation)
              b (context/brief {:scope "project/a" :version 1 :text "parent brief"})
              children [(observation {:scope (str "project/a/records/" (:id parent) ".edn")})
                        (observation {:scope "project/a/briefs/1.edn"})
                        (observation {:scope "project/a/records"})]
              parent! #(do (context/publish! cfg parent) (context/publish-brief! cfg b) :published)
              children! #(do (doseq [r children] (context/publish! cfg r)) :published)]
          (doseq [publish (if nested-first? [children! parent!] [parent! children!])]
            (is (= :published (value-or-error publish))))
          (is (= parent (value-or-error #(context/read-record cfg "project/a" (:id parent)))))
          (is (= b (value-or-error #(context/read-brief cfg "project/a" 1))))
          (is (= [parent] (value-or-error #(:items (context/query cfg {:scope "project/a"})))))
          (is (= 1 (value-or-error #(get-in (context/query cfg {:scope "project/a"}) [:scanned :entries]))))
          (doseq [child children]
            (is (= child (value-or-error #(context/read-record cfg (:scope child) (:id child)))))))))))

(deftest phrase-delimiters-and-field-boundaries
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root})
            a (observation {:text "parser tests are slow"})
            b (observation {:text "parser" :source "tests are slow"})]
        (doseq [r [a b]] (context/publish! cfg r))
        (is (= #{a b} (set (:items (context/query cfg {:scope "project/a" :query "parser\"tests are\""})))))
        (is (= [a] (:items (context/query cfg {:scope "project/a" :query "\"parser tests\""}))))
        (is (= #{a b} (set (:items (context/query cfg {:scope "project/a" :query "parser slow"})))))))))

(deftest explicit-passive-store-and-constructors
  (with-directory
    (fn [directory]
      (let [root (str directory "/missing") cfg (context/store {:root root})
            r (observation) b (context/brief {:scope "project/a" :version 1 :text "draft"})]
        (is (= {:root root :max-record-bytes 1048576} cfg))
        (is (= [nil nil []] ((juxt :source :provenance :tags) r)))
        (is (not-any? #(contains? r %) [:cwd :owner :run-id :agent :depth]))
        (is (nil? (:provenance b)))
        (is (= [] (:record-ids b)))
        (is (nil? (context/read-record cfg "project/a" (:id r))))
        (is (nil? (context/read-brief cfg "project/a" 1)))
        (is (= {:items [] :scanned {:entries 0 :records 0 :bytes 0}}
               (context/query cfg {:scope "project/a"})))
        (is (not (.exists (io/file root))))
        (doseq [bad [nil {} {:root "."} {:root root :hidden true}
                     {:root root :max-record-bytes 0} {:root root :max-record-bytes 16777217}
                     {:root root :max-record-bytes nil}]]
          (is (= :invalid-input (:kind (error-data #(context/store bad))))))))))

(deftest explicit-provenance-and-scope-isolation-survive-reopen
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root})
            provenance {:run "chosen-run" :session {:provider :codex :id "native"}
                        :revision "known-revision" :unknown nil :nested {:decision "保留"}}
            a (observation {:source "issue#6" :tags ["déjà" "decision"] :provenance provenance})
            b (assoc (observation {:scope "project/b" :text "other"}) :id (:id a))]
        (is (identical? a (context/publish! cfg a)))
        (context/publish! cfg b)
        (is (= a (context/read-record (context/store cfg) "project/a" (:id a))))
        (is (= b (context/read-record (context/store cfg) "project/b" (:id a))))
        (is (= provenance (:provenance (first (:items (context/query cfg {:scope "project/a"}))))))
        (is (= [a] (:items (context/query cfg {:scope "project/a"}))))
        (is (= [b] (:items (context/query cfg {:scope "project/b"}))))
        (is (= :record-exists (:kind (error-data #(context/publish! cfg a)))))
        (is (= a (context/read-record cfg "project/a" (:id a))))))))

(deftest closed-shapes-exact-identities-and-invalid-scopes
  (let [r (observation)]
    (doseq [scope [nil "" "." ".." "../outside" "project/../b" "/absolute" "Bad" "a//b" "a/" "a\\b"]]
      (is (= :invalid-input (:kind (error-data #(observation {:scope scope}))))))
    (doseq [options [{:text " "} {:source ""} {:provenance :implicit}
                     {:tags '("list")} {:tags [1]} {:cwd "/inferred"}]]
      (is (= :invalid-input (:kind (error-data #(observation options))))))
    (with-directory
      (fn [root]
        (let [cfg (context/store {:root root})]
          (doseq [id [nil (random-uuid) "prefix" "../escape" (subs (:id r) 0 8) (str/upper-case (:id r))]]
            (is (= :invalid-input (:kind (error-data #(context/read-record cfg "project/a" id))))))
          (doseq [bad [(dissoc r :source) (assoc r :extra true) (assoc r :recorded-at "yesterday")
                       (assoc r :format :clajent.context.record/v2)]]
            (is (failed? #(context/publish! cfg bad))))
          (is (empty? (seq (.listFiles (io/file root))))))))))

(deftest strict-admission-happens-before-filesystem-effects
  (with-directory
    (fn [directory]
      (doseq [bad [(observation {:provenance {:unreadable (keyword "not valid")}})
                   (observation {:provenance {:number (float 0.1)}})
                   (observation {:text (str "bad" (char 0xD800))})]]
        (let [root (str directory "/absent") cfg (context/store {:root root})]
          (is (failed? #(context/publish! cfg bad)))
          (is (not (.exists (io/file root))))))
      (is (= :invalid-input
             (:kind (error-data #(observation {:provenance (with-meta {} {:fn (fn [] nil)})})))))
      (let [root (str directory "/oversized") cfg (context/store {:root root :max-record-bytes 1})]
        (is (= :record-too-large (:kind (error-data #(context/publish! cfg (observation))))))
        (is (not (.exists (io/file root))))))))

(deftest explicit-brief-versions-remain-immutable
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) r (context/publish! cfg (observation))
            b1 (context/brief {:scope "project/a" :version 1 :text "phase1" :record-ids [(:id r)]
                              :provenance {:source "retained lesson" :revision "chosen"}})
            b2 (context/brief {:scope "project/a" :version 2 :text "phase2"})]
        (is (identical? b1 (context/publish-brief! cfg b1)))
        (context/publish-brief! cfg b2)
        (is (= b1 (context/read-brief (context/store cfg) "project/a" 1)))
        (is (= b2 (context/read-brief cfg "project/a" 2)))
        (is (nil? (context/read-brief cfg "project/a" 3)))
        (is (nil? (context/read-brief cfg "project/b" 1)))
        (is (= :brief-exists (:kind (error-data #(context/publish-brief! cfg (assoc b1 :text "replace"))))))
        (is (= "phase1" (:text (context/read-brief cfg "project/a" 1))))
        (doseq [version [0 -1 "1" nil 1.5]]
          (is (= :invalid-input (:kind (error-data #(context/read-brief cfg "project/a" version))))))
        (is (= :invalid-input (:kind (error-data #(context/brief {:scope "a" :version 1 :text "x" :record-ids ["prefix"]})))))))))

(deftest concurrent-independent-configs-have-one-winner-per-identity
  (with-directory
    (fn [root]
      (doseq [[entry publish read-back expected]
              [[(observation) context/publish! #(context/read-record %1 (:scope %2) (:id %2)) :record-exists]
               [(context/brief {:scope "project/a" :version 7 :text "same version"})
                context/publish-brief! #(context/read-brief %1 (:scope %2) (:version %2)) :brief-exists]]]
        (let [gate (promise)
              writers (mapv (fn [_] (future @gate
                                            (try (publish (context/store {:root root}) entry) :won
                                                 (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))) (range 8))]
          (deliver gate true)
          (let [results (mapv #(deref % 10000 ::pending) writers)]
            (is (= 1 (count (filter #{:won} results))))
            (is (= 7 (count (filter #{expected} results)))))
          (is (= entry (read-back (context/store {:root root}) entry))))))))

(deftest query-words-phrases-tags-sources-and-instant-order
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root})
            a (assoc (observation {:text "parser uses a stack" :tags ["perf"]})
                     :id "11111111-1111-1111-1111-111111111111" :recorded-at "2026-10-20T00:00:00.1Z")
            b (assoc (observation {:text "Parser tests are slow"})
                     :id "22222222-2222-2222-2222-222222222222" :recorded-at "2026-10-20T00:00:00.100Z")
            c (assoc (observation {:text "release" :source "url/parser"})
                     :id "33333333-3333-3333-3333-333333333333" :recorded-at "2026-10-20T00:00:00.2Z")]
        (doseq [r [b a c (observation {:scope "project/b" :text "parser hidden"})]] (context/publish! cfg r))
        (is (= [c a b] (:items (context/query cfg {:scope "project/a" :query "PARSER"}))))
        (is (= [a] (:items (context/query cfg {:scope "project/a" :query "parser stack"}))))
        (is (= [b] (:items (context/query cfg {:scope "project/a" :query "\"parser tests\""}))))
        (is (= [a] (:items (context/query cfg {:scope "project/a" :query "perf"}))))
        (is (= [c] (:items (context/query cfg {:scope "project/a" :limit 1}))))
        (is (= :invalid-input (:kind (error-data #(context/query cfg {:scope "project/a" :query "\"unclosed"})))))
        (is (= :invalid-input (:kind (error-data #(context/query cfg {})))))))))

(deftest case-folding-does-not-follow-host-locale
  (let [original (Locale/getDefault)]
    (try
      (Locale/setDefault (Locale/forLanguageTag "tr-TR"))
      (with-directory
        (fn [root]
          (let [cfg (context/store {:root root}) r (observation {:text "INPUT"})]
            (context/publish! cfg r)
            (is (= [r] (:items (context/query cfg {:scope "project/a" :query "input"})))))))
      (finally (Locale/setDefault original)))))

(deftest actual-byte-and-all-entry-budgets
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) a (observation {:text "λ"}) b (observation {:text "🦀"})]
        (context/publish! cfg a) (context/publish! cfg b)
        (let [bytes (+ (.length (record-file root "project/a" (:id a)))
                       (.length (record-file root "project/a" (:id b))))]
          (is (= {:entries 2 :records 2 :bytes bytes}
                 (:scanned (context/query cfg {:scope "project/a" :max-scan-bytes bytes :max-entries 2}))))
          (is (= :bytes (:budget (error-data #(context/query cfg {:scope "project/a" :query "nonmatch"
                                                                 :max-scan-bytes (dec bytes)}))))))
        (spit (io/file (.getParentFile (record-file root "project/a" (:id a))) "ignored.tmp") "ignored")
        (is (= :entries (:budget (error-data #(context/query cfg {:scope "project/a" :max-entries 2})))))
        (is (= 3 (get-in (context/query cfg {:scope "project/a" :max-entries 3}) [:scanned :entries])))
        (doseq [options [{:scope "project/a" :limit 0} {:scope "project/a" :limit 101}
                         {:scope "project/a" :max-scan-bytes 0} {:scope "project/a" :max-entries 10001}
                         {:scope "project/a" :query nil} {:scope "project/a" :extra true}]]
          (is (= :invalid-input (:kind (error-data #(context/query cfg options))))))))))

(deftest corruption-never-becomes-absence-or-a-filtered-result
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) r (observation) id (:id r) calls (atom 0)]
        (doseq [text ["{" "{}" (t/encode (assoc r :scope "project/other"))
                      (str (t/encode r) " {}") "#danger {:run true}"]]
          (put-raw! root "project/a" id text)
          (binding [*data-readers* {'danger (fn [_] (swap! calls inc))}]
            (is (failed? #(context/read-record cfg "project/a" id)))
            (is (= id (:id (error-data #(context/query cfg {:scope "project/a" :query "never matches"})))))))
        (is (zero? @calls))
        (let [small (context/store {:root root :max-record-bytes 1})]
          (is (= :record-too-large (:kind (error-data #(context/read-record small "project/a" id))))))))))

(deftest nonregular-and-symlink-final-paths-are-errors
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) id (str (random-uuid)) p (record-file root "project/a" id)]
        (.mkdirs p)
        (is (= :invalid-record-path (:kind (error-data #(context/read-record cfg "project/a" id)))))
        (.delete p)
        (Files/createSymbolicLink (.toPath p) (.toPath (io/file root "absent")) (make-array FileAttribute 0))
        (is (= :invalid-record-path (:kind (error-data #(context/read-record cfg "project/a" id)))))
        (is (= :invalid-record-path (:kind (error-data #(context/query cfg {:scope "project/a"})))))))))

(deftest root-symlink-parent-semantics-match-reads-and-query
  (with-directory
    (fn [directory]
      (let [physical (io/file directory "physical") deep (io/file physical "deep")
            alias (io/file directory "alias") _ (.mkdirs deep)
            _ (Files/createSymbolicLink (.toPath alias) (.toPath deep) (make-array FileAttribute 0))
            root (str alias "/..") cfg (context/store {:root root}) r (observation)]
        (context/publish! cfg r)
        (is (= root (:root cfg)))
        (is (= r (context/read-record (context/store {:root (str physical)}) "project/a" (:id r))))
        (is (= [r] (:items (context/query cfg {:scope "project/a"}))))))))

(deftest query-rejects-case-variant-record-names
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) r (assoc (observation) :id "abcdef01-abcd-abcd-abcd-abcdef012345")
            file (record-file root "project/a" (:id r))
            temporary (io/file (.getParentFile file) "case.tmp")
            upper (record-file root "project/a" (str/upper-case (:id r)))]
        (context/publish! cfg r)
        (Files/move (.toPath file) (.toPath temporary) (make-array java.nio.file.CopyOption 0))
        (Files/move (.toPath temporary) (.toPath upper) (make-array java.nio.file.CopyOption 0))
        (is (= :invalid-record-name (:kind (error-data #(context/query cfg {:scope "project/a"})))))))))

(deftest final-name-is-invisible-until-closed-content-is-published
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) r (observation {:text (apply str (repeat 10000 "λ"))})
            entered (promise) release (promise) closed-bytes (atom nil)
            link-var (ns-resolve 'clajent.context 'link!) original @link-var]
        (with-redefs-fn {link-var (fn [target temporary]
                                  (reset! closed-bytes (String. (Files/readAllBytes temporary) "UTF-8"))
                                  (deliver entered true) @release
                                  (original target temporary))}
          (fn []
            (let [writer (future (context/publish! cfg r))]
              (try
                (is (= true (deref entered 5000 ::missing)))
                (is (= (t/encode r) @closed-bytes))
                (is (nil? (context/read-record cfg "project/a" (:id r))))
                (is (= [] (:items (context/query cfg {:scope "project/a"}))))
                (deliver release true)
                (is (= r (deref writer 5000 ::missing)))
                (is (= r (context/read-record cfg "project/a" (:id r))))
                (finally (deliver release true) (deref writer 5000 nil))))))))))

(deftest failed-publication-leaves-neither-final-name-nor-temporary
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root}) r (observation)
            link-var (ns-resolve 'clajent.context 'link!)
            error (with-redefs-fn {link-var (fn [_ _] (throw (java.io.IOException. "synthetic link failure")))}
                    #(try (context/publish! cfg r) nil (catch java.io.IOException e e)))]
        (is (= "synthetic link failure" (.getMessage error)))
        (is (nil? (context/read-record cfg "project/a" (:id r))))
        (is (empty? (seq (.listFiles (.getParentFile (record-file root "project/a" (:id r)))))))))))

(deftest brief-corruption-identity-size-and-nonregular-paths
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root})
            b (context/brief {:scope "project/a" :version 1 :text "brief λ"})
            file (io/file root "scopes" "project/a" "@briefs" "1.edn") calls (atom 0)]
        (io/make-parents file)
        (spit file "{" :encoding "UTF-8")
        (is (failed? #(context/read-brief cfg "project/a" 1)))
        (doseq [[text expected-kind] [[(t/encode (assoc b :scope "project/b")) :invalid-input]
                                     [(t/encode (assoc b :version 2)) :invalid-input]
                                     [(t/encode (assoc b :format :unknown)) :unsupported-format]
                                     [(str (t/encode b) " {}") :invalid-input]
                                     ["#danger {:run true}" :invalid-input]]]
          (spit file text :encoding "UTF-8")
          (binding [*data-readers* {'danger (fn [_] (swap! calls inc))}]
            (is (= expected-kind (:kind (error-data #(context/read-brief cfg "project/a" 1)))))))
        (is (zero? @calls))
        (spit file (t/encode b) :encoding "UTF-8")
        (is (= :record-too-large
               (:kind (error-data #(context/read-brief (assoc cfg :max-record-bytes 1) "project/a" 1)))))
        (.delete file) (.mkdir file)
        (is (= :invalid-record-path (:kind (error-data #(context/read-brief cfg "project/a" 1)))))
        (.delete file)
        (Files/createSymbolicLink (.toPath file) (.toPath (io/file root "absent")) (make-array FileAttribute 0))
        (is (= :invalid-record-path (:kind (error-data #(context/read-brief cfg "project/a" 1)))))))))

(deftest cleanup-failure-retains-primary-and-reports-published-identity
  (with-directory
    (fn [root]
      (let [cfg (context/store {:root root})
            delete-var (ns-resolve 'clajent.context 'delete-temporary!)
            link-var (ns-resolve 'clajent.context 'link!)
            cleanup #(throw (java.io.IOException. "synthetic cleanup failure"))
            b (context/brief {:scope "project/a" :version 1 :text "published"})
            error (with-redefs-fn {delete-var (fn [_] (cleanup))}
                    #(try (context/publish-brief! cfg b) nil (catch Exception e e)))]
        (is (= {:kind :publication-cleanup-failed :published? true :scope "project/a" :identity 1}
               (ex-data error)))
        (is (= b (context/read-brief cfg "project/a" 1)))
        (is (= :brief-exists (:kind (error-data #(context/publish-brief! cfg b)))))
        (let [r (observation)
              primary (with-redefs-fn {delete-var (fn [_] (cleanup))
                                      link-var (fn [_ _] (throw (java.io.IOException. "primary link failure")))}
                        #(try (context/publish! cfg r) nil (catch Exception e e)))]
          (is (= "primary link failure" (.getMessage primary)))
          (is (= ["synthetic cleanup failure"] (mapv #(.getMessage %) (.getSuppressed primary))))
          (is (nil? (context/read-record cfg "project/a" (:id r)))))))))
