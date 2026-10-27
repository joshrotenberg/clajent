(ns clajent.skills-test
  (:require [clajent.skills :as skills] [clojure.test :refer [deftest is]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io] [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))

(defn definition
  ([] (definition 'invented.work :invented.work/overview))
  ([target id]
   {:format :clajent.skill/v1 :id id :version 1 :namespace target :summary "Use bounded work λ 🦀."
    :when ["An assignment needs a procedure."] :related ['invented.other]
    :operations {(symbol (str target) "work!") {:purpose "Do work." :arguments ["input"]
                  :returns "Plain result." :invariants ["Caller accepts the result."]
                  :examples [{:path "invented/example.clj" :var 'invented.example/demo}]}
                 (symbol (str target) "inspect") {:purpose "Observe." :arguments []
                  :returns "Facts." :invariants []}}
    :pitfalls ["Guidance grants no permissions."]
    :provenance {:status :proposed :library-revision "explicit-source" :sources []}}))
(defn selected [d] (skills/select [d] {:namespaces [(:namespace d)]}))
(defn kinds [report] (set (map :kind (:diagnostics report))))

(deftest strict-validation-normalizes-only-explicit-legacy-operations
  (let [d (definition) op 'invented.work/work! legacy (update d :operations #(into {} (map (fn [[k v]] [(keyword (str k)) v]) %)))]
    (is (:valid? (skills/validate d)))
    (is (not (:valid? (skills/validate legacy))))
    (is (= d (:definition (skills/validate legacy {:legacy-operations? true}))))
    (is (contains? (kinds (skills/validate legacy {:legacy-operations? true})) :legacy-operation-keywords))
    (is (not (:valid? (skills/validate (assoc-in legacy [:operations op] (get-in d [:operations op])) {:legacy-operations? true}))))))

(deftest schema-errors-are-visible-without-loading-or-invoking-apis
  (let [d (definition) calls (atom 0)]
    (doseq [bad [(assoc d :format :clajent.skill/v9) (assoc d :surprise true) (assoc d :version 0)
                 (assoc d :id :other/overview) (assoc d :namespace 'other)
                 (assoc-in d [:operations 'other/work!] (get-in d [:operations 'invented.work/work!]))
                 (assoc-in d [:provenance :status] :endorsed) (assoc d :summary (fn [] (swap! calls inc)))
                 (with-meta d {:x true}) (assoc d :summary (apply str (repeat 8193 "x")))]]
      (is (false? (:valid? (skills/validate bad)))))
    (is (= 0 @calls))
    (is (nil? (find-ns 'invented.work)))
    (let [report (skills/validate d {:api-index '#{invented.work/work!}})]
      (is (not (:valid? report)))
      (is (contains? (kinds report) :missing-api-reference)))
    (is (:valid? (skills/validate d {:api-index '#{invented.work/work! invented.work/inspect invented.example/demo}})))
    (is (not (:valid? (skills/validate d {:expected-namespace 'other}))))))

(deftest file-reader-is-exact-bounded-strict-utf8-and-tag-free
  (with-directory
    (fn [root]
      (let [text (pr-str (definition)) file (write! root "skill.edn" text)
            bytes (alength (.getBytes text "UTF-8")) loaded (skills/read-file file {:max-bytes bytes})]
        (is (= (definition) (:definition loaded)))
        (is (= bytes (:bytes loaded)))
        (is (= 64 (count (:sha256 loaded))))
        (is (= :skill-too-large (:kind (error-data #(skills/read-file file {:max-bytes (dec bytes)})))))
        (doseq [suffix [" nil" " {}" "\n42"]]
          (let [p (write! root "trailing.edn" (str text suffix))]
            (is (= :invalid-skill-edn (:kind (error-data #(skills/read-file p)))))))
        (doseq [prefix ["#=(System/exit 1)" "#invented/run {}" "#inst \"2026-01-01T00:00:00Z\"" "#uuid \"00000000-0000-0000-0000-000000000000\"" "#_{}" "^:x {}" "\\a"]]
          (let [p (write! root "tag.edn" (str prefix " " text))]
            (is (= :unsupported-skill-edn (:kind (error-data #(skills/read-file p)))))))
        (let [p (write! root "invalid.edn" "")]
          (with-open [out (io/output-stream p)] (.write out (byte-array [(unchecked-byte 255)])))
          (is (= :invalid-skill-encoding (:kind (error-data #(skills/read-file p))))))
        (is (= :invalid-skill (:kind (error-data #(skills/read-file (write! root "invalid-schema.edn" "{}"))))))
        (is (= :invalid-input (:kind (error-data #(skills/read-file "relative.edn")))))))))

(deftest reader-preflight-bounds-depth-even-for-forms-the-schema-would-reject
  (with-directory
    (fn [root]
      (let [p (write! root "deep.edn" (str (apply str (repeat 33 "[")) "0" (apply str (repeat 33 "]"))))]
        (is (= :skill-depth-limit (:kind (error-data #(skills/read-file p))))))
      (let [d (assoc (definition) :summary "Quotes \" ; #_{} ^:metadata and \\ characters are just text.")]
        (is (= d (:definition (skills/read-file (write! root "quoted.edn" (str ";comment\n" (pr-str d) "\n;tail"))))))))))

(deftest explicit-catalog-does-not-discover-or-follow-symlinks
  (with-directory
    (fn [root]
      (let [d (definition 'invented.foo-bar :invented.foo-bar/overview)
            p (write! root "invented/foo_bar.edn" (pr-str d))]
        (is (= d (:definition (skills/read-catalog root 'invented.foo-bar)))))
      (is (= :invalid-input (:kind (error-data #(skills/read-catalog root 'invented/escape)))))
      (is (= :skill-read-failed (:kind (error-data #(skills/read-catalog root 'invented.work)))))
      (let [real (write! root "actual.edn" (pr-str (definition))) link (.toPath (io/file root "link.edn"))]
        (Files/createSymbolicLink link (.toPath (io/file real)) (make-array FileAttribute 0))
        (is (= :unsafe-skill-path (:kind (error-data #(skills/read-file (str link))))))))))

(deftest selection-is-explicit-deterministic-and-rejects-ambiguity
  (let [a (definition) b (definition 'invented.z :invented.z/overview)
        query {:namespaces '[invented.z invented.work]}
        selected-a (skills/select [a b] query) selected-b (skills/select [b a] query)]
    (is (= selected-a selected-b))
    (is (= '[invented.work invented.z] (mapv :namespace (:items selected-a))))
    (is (= '[invented.work/inspect invented.work/work!] (get-in selected-a [:pins 0 :operations])))
    (is (= '[invented.work/work!] (get-in (skills/select [a] {:namespaces '[invented.work] :operations '[invented.work/work!]}) [:pins 0 :operations])))
    (doseq [bad [[a a] [a (assoc a :version 2)] [a (assoc a :id :invented.work/other)]]]
      (is (= :ambiguous-skill (:kind (error-data #(skills/select bad {:namespaces '[invented.work]}))))))
    (doseq [query [{:namespaces '[missing]} {:namespaces '[invented.work] :operations '[invented.work/missing]}
                   {:namespaces '[invented.work invented.z] :operations '[invented.work/work!]}]]
      (is (= :selection-missing (:kind (error-data #(skills/select [a b] query))))))
    (is (= :invalid-input (:kind (error-data #(skills/select [a] {:namespaces '[invented.work invented.work]})))))))

(deftest render-admits-whole-skill-blocks-with-exact-budget-and-hashes
  (let [d (definition) selection (selected d) full (skills/render selection {:max-chars 10000}) n (:chars full)
        exact (skills/render selection {:max-chars n}) cut (skills/render selection {:max-chars (dec n)})]
    (is (:complete? full))
    (is (= full (assoc exact :max-chars 10000)))
    (is (= n (count (:text full))))
    (is (= 64 (count (:sha256 full))))
    (is (str/includes? (:text full) "Caller accepts the result."))
    (is (str/includes? (:text full) "λ 🦀"))
    (is (= "" (:text cut)))
    (is (= 0 (:chars cut)))
    (is (false? (:complete? cut)))
    (is (= 1 (count (:omitted cut))))
    (is (= :render-budget (get-in cut [:diagnostics 0 :kind])))
    (is (= n (get-in cut [:diagnostics 0 :required-chars])))
    (is (= :invalid-input (:kind (error-data #(skills/render selection {:max-chars 0})))))))

(deftest render-checks-pins-and-does-not-include-unselected-operations
  (let [d (definition) selection (skills/select [d] {:namespaces '[invented.work] :operations '[invented.work/inspect]})
        rendered (skills/render selection {:max-chars 10000})]
    (is (not (str/includes? (:text rendered) "Caller accepts the result.")))
    (is (= :invalid-input (:kind (error-data #(skills/render (assoc-in selection [:pins 0 :sha256] (apply str (repeat 64 "0"))) {:max-chars 10000})))))))

(deftest unknown-revision-remains-unknown-and-malformed-scalar-spellings-fail
  (let [d (assoc-in (definition) [:provenance :library-revision] nil)
        report (skills/validate d)]
    (is (:valid? report))
    (is (nil? (get-in report [:definition :provenance :library-revision])))
    (is (contains? (kinds report) :unrecorded-library-revision)))
  (is (false? (:valid? (skills/validate (assoc (definition) :id (keyword "invented.work" "bad name"))))))
  (is (false? (:valid? (skills/validate (assoc-in (definition) [:provenance :guidance-verification] (keyword "bad name")))))))

(deftest render-order-budget-omits-a-large-block-then-admits-a-smaller-one
  (let [large (assoc (definition) :summary (apply str (repeat 4000 "x")))
        small (definition 'invented.z :invented.z/overview)
        budget (:chars (skills/render (selected small) {:max-chars 10000}))
        rendered (skills/render (skills/select [small large] {:namespaces '[invented.z invented.work]}) {:max-chars budget})]
    (is (false? (:complete? rendered)))
    (is (= [:invented.z/overview] (mapv :id (:included rendered))))
    (is (= [:invented.work/overview] (mapv :id (:omitted rendered))))
    (is (= budget (:chars rendered)))))

(deftest changed-files-and-ancestor-links-are-diagnosed-without-writing-archives
  (with-directory
    (fn [root]
      (let [file (write! root "change.edn" (pr-str (definition))) original @#'clajent.skills/file-bytes
            data (with-redefs-fn {#'clajent.skills/file-bytes (fn [p limit] (let [b (original p limit)] (spit file " " :append true) b))}
                   #(error-data (fn [] (skills/read-file file))))]
        (is (= :skill-changed (:kind data))))
      (let [actual (.toPath (io/file root "actual")) _ (Files/createDirectory actual (make-array FileAttribute 0))
            _ (write! (str actual) "skill.edn" (pr-str (definition))) link (.toPath (io/file root "linked"))]
        (Files/createSymbolicLink link actual (make-array FileAttribute 0))
        (is (= :unsafe-skill-path (:kind (error-data #(skills/read-file (str link "/skill.edn"))))))))))

(deftest malformed-edn-has-the-same-typed-contract-on-both-runtimes
  (with-directory
    (fn [root]
      (doseq [text ["{:summary}" "{:a 1 :a 2}" "\"\\q\""]]
        (let [file (write! root "malformed.edn" text)]
          (is (= :invalid-skill-edn (:kind (error-data #(skills/read-file file))))))))))

(deftest rendering-is-independent-of-caller-print-settings
  (let [d (definition) selection (selected d) expected (skills/render selection {:max-chars 10000})]
    (binding [*print-length* 0 *print-level* 0 *print-meta* true *print-readably* false *print-namespace-maps* true]
      (is (:valid? (skills/validate d)))
      (is (= selection (selected d)))
      (is (= expected (skills/render selection {:max-chars 10000}))))))

(deftest selection-requires-an-explicit-prior-legacy-conversion-receipt
  (let [d (definition) legacy (update d :operations #(into {} (map (fn [[k v]] [(keyword (str k)) v]) %)))
        report (skills/validate legacy {:legacy-operations? true})]
    (is (= (selected d) (selected (:definition report))))
    (is (= :invalid-skill (:kind (error-data #(selected legacy)))))
    (is (= :invalid-input (:kind (error-data #(skills/select [legacy] {:namespaces '[invented.work] :legacy-operations? true})))))))


(deftest deftests-are-top-level-so-they-register-at-load
  (let [resource (io/resource "clajent/skills_test.clj")
        forms (when resource
                (with-open [r (java.io.PushbackReader. (io/reader resource))]
                  (binding [*read-eval* false]
                    (doall (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} r)))))))
        declared (fn [xs] (vec (keep #(when (and (seq? %) (= 'deftest (first %))) (second %)) xs)))
        top-level (declared forms)
        anywhere (declared (mapcat #(tree-seq coll? seq %) forms))]
    (is (some? resource))
    (is (= (count top-level) (count (set top-level))))
    (is (= (sort top-level) (sort anywhere)) (pr-str {:nested (vec (remove (set top-level) anywhere))}))))

(defn- admission [root text]
  (let [admissions (atom 0) file (write! root "admission.edn" text)
        data (with-redefs [edn/read (fn [& _] (swap! admissions inc)
                                      (throw (ex-info "reader admitted" {:kind :reader-admitted})))]
               (error-data #(skills/read-file file)))]
    (is (= text (slurp file)))
    [(:kind data) @admissions]))

(deftest reader-preflight-ends-comments-at-lf-or-cr
  (with-directory
    (fn [root]
      (let [deep (str (apply str (repeat 33 "[")) "0" (apply str (repeat 33 "]")))]
        (doseq [[label eol] [[:lf "\n"] [:cr "\r"] [:crlf "\r\n"]]
                [build expected] [[#(str "; hidden" % deep) :skill-depth-limit]
                                  [#(str "; hidden" % "^:x {}") :unsupported-skill-edn]
                                  [#(str "; hidden" % "\\a") :unsupported-skill-edn]
                                  [#(str "{:a 1 ; hidden" % "^:x :b 2}") :unsupported-skill-edn]
                                  [#(str "[0 ; hidden" % "\\a]") :unsupported-skill-edn]]]
          (let [text (build eol)]
            (when (= :cr label) (is (and (str/includes? text "\r") (not (str/includes? text "\n")))))
            (is (= [expected 0] (admission root text)) (pr-str [label expected]))))
        (doseq [eol ["\n" "\r" "\r\n"]]
          (is (= [:reader-admitted 1] (admission root (str "; ^:x \\a #_ [[[[" eol "{}")))))))))

(deftest reader-preflight-admits-only-direct-bounded-namespace-map-headers
  (with-directory
    (fn [root]
      (let [token (fn [n] (apply str (repeat n "a")))
            nest (fn [open close n body] (str (apply str (repeat n open)) body (apply str (repeat n close))))
            check (fn [expected texts]
                    (doseq [text texts]
                      (is (= expected (admission root text)) (subs text 0 (min 24 (count text))))))]
        (check [:unsupported-skill-edn 0]
               [(str (apply str (repeat 5000 "#:a")) "{}") (str (apply str (repeat 5000 "#:a ")) "{}")
                "#:{}" "#:" "#:#:a{}" "#:a" "#:a/b{}" "#::a{}" "#:a.{}" "#:a #:b{}" "#:a#_{}" "#:a x{}"
                "#:a ;c\n{}" "#:\u00e9{}" "[#:a #:b{}]" (str "#:" (token 257) "{}")])
        (check [:skill-depth-limit 0] [(nest "[" "]" 32 "#:a{}") (nest "#:a{" "}" 33 "")])
        (check [:reader-admitted 1]
               ["#{1 2}" "#:a{}" "#: a{}" "#:\t\f\u2003a{}" "#: ; before\na{}" "#: ; before\ra{}" "#:a {:b 1}" "#:a,\t\r\n{:b 1}" (str "#:" (token 256) "{}")
                (nest "[" "]" 32 "0") (nest "[" "]" 31 "#:a{}") (nest "#:a{" "}" 32 "")
                (pr-str "#:a#:a#:a ^ \\ ;") "; #:a#:b\r{}"])))))

(deftest valid-definitions-survive-comment-terminators-and-namespaced-maps
  (with-directory
    (fn [root]
      (let [d (definition) text (pr-str d)
            read-def (fn [s] (try (:definition (skills/read-file (write! root "valid.edn" s)))
                                 (catch clojure.lang.ExceptionInfo e {:read-error (:kind (ex-data e))})))]
        (doseq [eol ["\n" "\r" "\r\n"]
                form [(str "; lead ^:x \\a" eol text) (str text eol "; tail") (str "; a" eol text eol "; z" eol)
                      (str/replace-first text " " (str " ; mid ^ \\" eol)) (str text " ; eof")]]
          (is (= d (read-def form))))
        (let [quoted (assoc d :summary "Line ; one\r^:x \\a #_{} two")]
          (is (= quoted (read-def (str/replace (pr-str quoted) "\\r" "\r")))))
        (let [body (str/join ", " (for [[k v] (:operations d)] (str (name k) " " (pr-str v))))
              shell (pr-str (assoc d :operations :ns-map-ops))]
          (doseq [before ["" " " "\t" "\r\n" "," "\f" "\u2003" "; before\n" "; before\r"]
                  gap ["" " " "," ", " "\r\n\t" "\f" "\u2003"]]
            (is (= d (read-def (str/replace shell ":ns-map-ops" (str "#:" before "invented.work" gap "{" body "}")))))))
        (let [empty-map (assoc-in d [:provenance :source-sha256] {})
              shell (pr-str empty-map)]
          (doseq [header ["#:a{}" "#:a {}" "#:a,{}"]]
            (is (= empty-map (read-def (str/replace shell ":source-sha256 {}" (str ":source-sha256 " header)))))))))))

