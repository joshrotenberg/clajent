(ns clajent.recall-test
  "Recall over fixture archives in a temp directory: never the real ones.
  Needs pod-sqlite and zstd on the PATH."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.internal.redact :refer [redact]]
            [clajent.internal.recall-projection :as p]
            [clajent.mcp.recall :as mcp-recall]
            [clajent.recall :as recall]
            [presa.client :as client]
            [presa.server :as server]))

(deftest redaction
  (testing "complete credential values (#350)"
    (doseq [[before after]
            [["PASSWORD=\"my secret pass phrase\"" "PASSWORD=\"[redacted:assignment]\""]
             ["postgres://admin:Sup3rS3cretPw@db.example.com/x"
              "postgres://admin:[redacted:url]@db.example.com/x"]
             ["curl -u admin:hunter2secret" "curl -u admin:[redacted:curl]"]
             ["Authorization: Basic YWRtaW46aHVudGVyMnNlY3JldA=="
              "Authorization: Basic [redacted:basic]"]
             ["{\"password\": \"hunter2 is my pw\"}" "{\"password\": \"[redacted:assignment]\"}"]
             ["PASSWORD='my secret; pass, phrase' next" "PASSWORD='[redacted:assignment]' next"]
             ["PASSWORD=`my secret; pass, phrase` next" "PASSWORD=`[redacted:assignment]` next"]
             ["{\\\"password\\\": \\\"hunter2 is my pw\\\"}"
              "{\\\"password\\\": \\\"[redacted:assignment]\\\"}"]
             ["PASSWORD=abcdef, then continue the sentence." "PASSWORD=[redacted:assignment], then continue the sentence."]
             ["PASSWORD=abcdef; then continue the sentence." "PASSWORD=[redacted:assignment]; then continue the sentence."]
             ["curl --user admin:hunter2secret https://example.com"
              "curl --user admin:[redacted:curl] https://example.com"]
             ["PASSWORD=\"sk_live_abcdefghijklmnopqrstuvwx and more\"" "PASSWORD=\"[redacted:assignment]\""]
             ["API_TOKEN=sk-ant-abcdefghijklmnopqrstuvwxyz0123" "API_TOKEN=[redacted:anthropic]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "review follow-ups (#350)"
    (doseq [[before after]
            [["password: \"pa\\\"ss word\" next" "password: \"[redacted:assignment]\" next"]
             ["\\\"password\\\": \\\"a\\\\\\\"b\\\" next" "\\\"password\\\": \\\"[redacted:assignment]\\\" next"]
             ["password: \"abc def with no closing quote" "password: \"[redacted:assignment]"]
             ["password: \"abc def\nnext line" "password: \"[redacted:assignment]\nnext line"]
             ["curl -s https://x.io -u admin:hunter2secret" "curl -s https://x.io -u admin:[redacted:curl]"]
             ["curl --user=admin:hunter2secret https://x.io" "curl --user=admin:[redacted:curl] https://x.io"]
             ["curl -uadmin:hunter2secret https://x.io" "curl -uadmin:[redacted:curl] https://x.io"]
             ["redis://:hunter2secret@cache.local:6379" "redis://:[redacted:url]@cache.local:6379"]
             ["postgres://u:p@ss@h/db" "postgres://u:[redacted:url]@h/db"]
             ["Authorization: Basic YWRtaW46aHVudGVyMg==" "Authorization: Basic [redacted:basic]"]
             ["{\"Authorization\": \"Basic YWRtaW46aHVudGVyMg==\"}" "{\"Authorization\": \"Basic [redacted:basic]\"}"]
             ["curl -H 'Authorization: Basic YWRtaW46aHVudGVyMg==' x" "curl -H 'Authorization: Basic [redacted:basic]' x"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "third review (#350)"
    (doseq [[before after]
            [["Authorization: Basic dTpw" "Authorization: Basic [redacted:basic]"]
             ["PASSWORD=\"x\" SECRET_TAIL" "PASSWORD=\"[redacted:assignment]\" SECRET_TAIL"]
             ["{\"a\": \"{\\\"password\\\":\\\"hunter2 is my pw\\\"}\"}"
              "{\"a\": \"{\\\"password\\\":\\\"[redacted:assignment]\\\"}\"}"]
             ["\"{\\\"b\\\": \\\"{\\\\\\\"password\\\\\\\": \\\\\\\"hunter2 is my pw\\\\\\\"}\\\"}\""
              "\"{\\\"b\\\": \\\"{\\\\\\\"password\\\\\\\": \\\\\\\"[redacted:assignment]\\\\\\\"}\\\"}\""]
             ["curl -u 'admin:my secret password' https://x.io"
              "curl -u 'admin:[redacted:curl]' https://x.io"]
             ["curl -u \"admin:pw\" https://x.io" "curl -u \"admin:[redacted:curl]\" https://x.io"]
             ["curl -u admin:'my secret password' https://x.io" "curl -u admin:[redacted:curl] https://x.io"]
             ["curl -u :hunter2secret https://x.io" "curl -u :[redacted:curl] https://x.io"]
             ["curl -su admin:pw https://x.io" "curl -su admin:[redacted:curl] https://x.io"]
             ["curl -Lu admin:pw https://x.io" "curl -Lu admin:[redacted:curl] https://x.io"]
             ["curl --user=admin:pw https://x.io" "curl --user=admin:[redacted:curl] https://x.io"]
             ["curl -uadmin:pw https://x.io" "curl -uadmin:[redacted:curl] https://x.io"]
             ["curl -u a:one https://x.io -u b:two" "curl -u a:[redacted:curl] https://x.io -u b:[redacted:curl]"]
             ["curl 'https://x.io/?a=1&b=2' -u admin:pw" "curl 'https://x.io/?a=1&b=2' -u admin:[redacted:curl]"]
             ["x=1 && sudo FOO=bar curl https://x.io -u admin:pw" "x=1 && sudo FOO=bar curl https://x.io -u admin:[redacted:curl]"]
             ["echo $(curl -u admin:pw https://x.io)" "echo $(curl -u admin:[redacted:curl] https://x.io)"]
             ["curl -d 'a b' -H 'X: y' --compressed --retry 3 --max-time 5 https://x.io -u admin:pw"
              "curl -d 'a b' -H 'X: y' --compressed --retry 3 --max-time 5 https://x.io -u admin:[redacted:curl]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent"))
    (let [secret (apply str (repeat 2001 "s"))]
      (is (= "PASSWORD=\"[redacted:assignment]\" SECRET_TAIL"
             (redact (str "PASSWORD=\"" secret "\" SECRET_TAIL")))
          "a long quoted secret is redacted whole")
      (is (= "PASSWORD=\"[redacted:assignment]" (redact (str "PASSWORD=\"" secret "SECRET_TAIL")))))
    (doseq [s ["Authorization: Basic username and password"
               "Basic standard headers are supported"
               "curl is a CLI. docker run -u 1000:1000 img"
               "echo curl; docker run -u 1000:1000 img"
               "docker run -u 1000:1000 img"]]
      (is (= s (redact s)) s)))
  (testing "linear time"
    (doseq [[label s] [["scheme-like prefix" (str (apply str (repeat 32768 "a-")) "://example.com")]
                       ["many @ in a password" (str "http://u:" (apply str (repeat 32768 "a@")) "x")]
                       ["many curl starts" (apply str (repeat 16384 ";a=b"))]]]
      (let [start (System/nanoTime)
            out (redact s)
            ms (/ (- (System/nanoTime) start) 1e6)]
        (is (string? out))
        (is (< ms 2000) (str label ": " ms " ms")))))
  (testing "fourth review (#350)"
    (let [start (System/nanoTime)
          out (redact (str (apply str (repeat 32768 "a-")) "SECRET=hunter2secret"))
          ms (/ (- (System/nanoTime) start) 1e6)]
      (is (str/ends-with? out "SECRET=[redacted:assignment]"))
      (is (not (str/includes? out "hunter2secret")))
      (is (< ms 2000) (str "long name: " ms " ms")))
    (doseq [n [65536 1048576]]
      (is (= "PASSWORD=[redacted:assignment]" (redact (str "PASSWORD=" (apply str (repeat n "a")))))
          (str n " characters")))
    (is (= "PASSWORD=[redacted:assignment], then" (redact "PASSWORD=abcdef, then")))
    (doseq [[before after]
            [["PASSWORD=\"123456\"" "PASSWORD=\"[redacted:assignment]\""]
             ["PASSWORD='123456'" "PASSWORD='[redacted:assignment]'"]
             ["PASSWORD=123456" "PASSWORD=123456"]
             ["max_tokens: 4000" "max_tokens: 4000"]
             ["{\"Authorization\":\"Basic dTpw\"}" "{\"Authorization\":\"Basic [redacted:basic]\"}"]
             ["{\\\"Authorization\\\":\\\"Basic dTpw\\\"}" "{\\\"Authorization\\\":\\\"Basic [redacted:basic]\\\"}"]
             ["{\\\\\\\"Authorization\\\\\\\":\\\\\\\"Basic dTpw\\\\\\\"}"
              "{\\\\\\\"Authorization\\\\\\\":\\\\\\\"Basic [redacted:basic]\\\\\\\"}"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "fifth review (#350)"
    (doseq [[before after]
            [["PASSWORD=abcdef;;SECRET=othersecret" "PASSWORD=[redacted:assignment];;SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef,,SECRET=othersecret" "PASSWORD=[redacted:assignment],,SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef;SECRET=othersecret" "PASSWORD=[redacted:assignment];SECRET=[redacted:assignment]"]
             ["PASSWORD=12;SECRET=othersecret" "PASSWORD=12;SECRET=[redacted:assignment]"]
             ["PASSWORD=abc;SECRET=othersecret" "PASSWORD=abc;SECRET=[redacted:assignment]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent"))
    (testing "titles are redacted before they are cut"
      (let [prompt (str (apply str (repeat 150 "x")) " PASSWORD=" (apply str (repeat 100 "s")))]
        (doseq [t [(p/title {:type :user :text prompt})
                   (second (p/claude-title {"type" "custom-title" "customTitle" prompt}))
                   (second (p/claude-title {"type" "ai-title" "aiTitle" prompt}))]]
          (is (not (str/includes? t "ssss")))
          (is (str/includes? t "[redacted:assignment]"))))))
  (testing "a quote that never closes costs little"
    (let [s (apply str (repeat 131072 "token: \""))
          start (System/nanoTime)
          out (redact s)
          ms (/ (- (System/nanoTime) start) 1e6)]
      (is (not (str/includes? out "token: \"token")))
      (is (< ms 3000) (str ms " ms"))))
  (testing "nothing origin/main redacted survives (#350)"
    (doseq [[before secret]
            [["https://u:password=abc@host/path?code=Sensitive7z" "Sensitive7z"]
             ["Authorization: Basic dTpwAATOKEN=#Sensitive7z" "Sensitive7z"]
             ["PASSWORD=abcdef;SECRET=othersecret" "othersecret"]
             ["PASSWORD=abcdef,SECRET=othersecret" "othersecret"]
             ["API_KEY=abcdefgh;tail" "abcdefgh"]
             ["API_KEY=abcdefgh,tail" "abcdefgh"]
             ["API_KEY = abcdefgh" "abcdefgh"]
             ["API_KEY: abcdefgh" "abcdefgh"]
             ["API_KEY=;PASSWORD=abcdefgh" "abcdefgh"]
             ["glpat-production_API_KEY =hunter2secret" "hunter2secret"]
             ["sk_live_production_API_KEY=hunter2secret" "hunter2secret"]
             ["npm_production_API_KEY:hunter2secret" "hunter2secret"]
             ["\"glpat-production_API_KEY\": \"hunter2secret\"" "hunter2secret"]
             ["a=b;PASSWORD=hunter2secret;SECRET=othersecret" "hunter2secret"]
             ["a=b;PASSWORD=hunter2secret;SECRET=othersecret" "othersecret"]
             ["-eyJabcdefghijk.abcdefghijk.abcdefghijk" "eyJabcdefghijk"]
             [(str "eyJabcdefghijk." (apply str (repeat 600 "b")) ".abcdefghijk") "abcdefghijk"]
             [(str "eyJabcdefghijk.abcdefghijk." (apply str (repeat 5000 "c"))) "cccccccccc"]
             [(str "PASSWORD=\"" (apply str (repeat 2001 "s")) "\"") "ssssssssss"]
             [(str "PASSWORD=" (apply str (repeat 70000 "s"))) "ssssssssss"]
             ["PASSWORD=firstsecret SECRET=secondsecret TOKEN=thirdsecret" "secondsecret"]
             ["PASSWORD=firstsecret SECRET=secondsecret TOKEN=thirdsecret" "thirdsecret"]
             ["export A_PASSWORD=hunter2secret B_TOKEN=othersecret" "othersecret"]]]
      (let [out (redact before)]
        (is (not (str/includes? out secret)) (subs before 0 (min 60 (count before))))))
    ;; the secret part of the first (shorter) rows: the first assignment's value too
    (is (not (str/includes? (redact "PASSWORD=firstsecret SECRET=secondsecret") "firstsecret"))))
  (testing "prose, short unquoted words, and ordinary URLs stay unchanged"
    (doseq [s ["https://example.com/path?q=value" "Please change your password soon."
               "PASSWORD=short" "max_tokens: 4000"
               "docker run -u 1000:1000 img" "docker run --user root:root img"
               "http://example.com:8080?e=a@b.c" "http://example.com:8080/x@y.z"
               "Authorization: Basic authentication is used"
               "password: \"\"" "token: \"12345\"" "password=\"\""]]
      (is (= s (redact s)) s))))

;; The implementation on origin/main before the tokenizing pass (#375), copied
;; whole as the reference for the differential test below and used for nothing
;; else.
(def ^:private ref-assign-start
  "The start of an assignment, case-insensitive (the pattern using it carries
  (?i)): a name with a secret word, its optional (possibly escaped) quote, the
  separator."
  (let [word "(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)"]
    ;; The name starts where the previous character is not a name character and
    ;; runs possessively up to the first secret word, so a long name is scanned
    ;; once, not from every boundary inside it.
    (str "(?<![A-Z0-9_.-])(?:(?!" word ")[A-Z0-9_.-])*+" word "[A-Z0-9_.-]*+(?:\\\\*[\"'])?\\s*[=:]")))

(def ^:private ref-assign-name
  (str "(?i)(" ref-assign-start "\\s*)"))

(def ^:private ref-rules
  ;; [kind pattern groups-kept anchors]: groups-kept leading groups stay in the
  ;; text. A rule runs only when one of its anchors occurs in the lowercased
  ;; text; every match contains an anchor, so the check changes no result and
  ;; skips most regex scans (redaction was most of the indexing time).
  [["private_key" #"(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(?:-----END [A-Z ]*PRIVATE KEY-----|\z)" 0 ["private key-----"]]
   ["anthropic" #"sk-ant-[A-Za-z0-9_-]{20,}" 0 ["sk-ant-"]]
   ["openai" #"\bsk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{20,}" 0 ["sk-"]]
   ["github" #"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,})" 0 ["ghp_" "gho_" "ghu_" "ghs_" "ghr_" "github_pat_"]]
   ["aws" #"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b" 0 ["akia" "asia"]]
   ["slack" #"\bxox[abposr]-[A-Za-z0-9-]{10,}" 0 ["xox"]]
   ["google" #"\bAIza[0-9A-Za-z_-]{35}" 0 ["aiza"]]
   ["jwt" #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}" 0 ["eyj"]]
   ["bearer" #"(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{16,})" 1 ["bearer"]]
   ;; Quoted values: (escaped character | any character but the closing quote),
   ;; on one line, up to the closing quote or the end of the line, so an unclosed
   ;; quote redacts to the end of the line. The name may be quoted, and the
   ;; quotes escaped, as in JSON tool arguments.
   ["assignment" (re-pattern (str ref-assign-name "([\"'`])((?:\\\\.?+|(?!\\2)[^\\\\\\n\\r])++)")) 2
    ["secret" "token" "passw" "key"]]
   ;; JSON in JSON, at any depth: the delimiters are backslashes and a quote,
   ;; and the value closes at the same delimiter not preceded by a backslash
   ["assignment" (re-pattern (str ref-assign-name "(\\\\+)([\"'`])((?:(?!(?<!\\\\)\\2\\3)[^\\n\\r])++)")) 3
    ["secret" "token" "passw" "key"]]
   ;; The run of characters up to whitespace, a quote, , or ; (as before); redact
   ;; exempts a run of fewer than 6 characters.
   ["assignment" (re-pattern (str ref-assign-name "([^\\s\"'`,;\\\\]++)")) 1
    ["secret" "token" "passw" "key"] :unquoted]
   ;; URL, Basic and curl run after the assignment rules, so a secret an
   ;; assignment rule would hide is redacted first and these only add to it.
   ;; userinfo cannot contain / ? or #, and the authority ends at the first of
   ;; them; the user may be empty, the password may contain @ (an @ followed by
   ;; another @ in the same run). The scheme starts only where the previous
   ;; character is not a scheme character, and the quantifiers are possessive,
   ;; so no part of a long input is scanned twice.
   ["url" #"(?i)((?<![A-Za-z0-9+.-])[a-z][a-z0-9+.-]*+://[^\s/:@\"'`?#]*+:)((?:[^\s/?#\"'`@]++|@(?=[^@\s/?#\"'`]*+@))++)(?=@[^@\s/?#\"'`]*+(?:[/?#\s\"'`]|\z))" 1 ["://"]]
   ;; the credential is base64 that decodes to user:password, so "Authorization:
   ;; Basic authentication is used" is prose (checked in redact)
   ["basic" #"(?i)(\bauthorization(?:\\*[\"'])?\s*:\s*(?:\\*[\"'])?basic\s+)([A-Za-z0-9+/]++={0,2})(?![A-Za-z0-9+/=])" 1 ["authorization"]]
   ;; a curl command (at command position) to the end of the line; its -u/--user
   ;; credentials are redacted by ref-redact-curl-args
   ["curl" #"(?im)((?:^|[|;&`]|\$\()[ \t]*+(?:sudo[ \t]++)?(?:[A-Za-z_][A-Za-z0-9_]*+=[^\s;|&`]*+[ \t]++)*+curl(?=\s|\z))([^\n]*+)" 1 ["curl"]]])

(defn- ref-basic-credential?
  "Whether s is base64 that decodes to text containing a colon (user:password)."
  [s]
  (try (boolean (some #(= 58 %) (.decode (java.util.Base64/getDecoder) ^String s)))
       (catch IllegalArgumentException _ false)))

(defn- ref-shell-word-end
  "The index after the shell word starting at i: quotes and backslashes respected,
  an unclosed quote running to the end."
  [^String s i]
  (let [n (count s)]
    (loop [i i q nil]
      (if (>= i n)
        n
        (let [c (.charAt s i)]
          (cond
            (and (nil? q) (Character/isWhitespace c)) i
            (= c \\) (if (= q \') (recur (inc i) q) (recur (+ i 2) q))
            (and (nil? q) (or (= c \') (= c \"))) (recur (inc i) c)
            (= c q) (recur (inc i) nil)
            :else (recur (inc i) q)))))))

(defn- ref-redact-credential
  "A -u argument with the text after its first colon replaced; the quote that
  holds the colon is kept closed. Without a colon or a password, unchanged."
  [^String w]
  (let [n (count w)
        [c q] (loop [i 0 q nil]
                (when (< i n)
                  (let [ch (.charAt w i)]
                    (cond
                      (= ch \:) [i q]
                      (and (= ch \\) (not= q \')) (recur (+ i 2) q)
                      (and (nil? q) (or (= ch \') (= ch \"))) (recur (inc i) ch)
                      (= ch q) (recur (inc i) nil)
                      :else (recur (inc i) q)))))]
    (if (and c (seq (subs w (inc c))) (not= (subs w (inc c)) (str q)))
      (str (subs w 0 (inc c)) "[redacted:curl]" q)
      w)))

(defn- ref-redact-curl-args
  "The arguments of a curl command with every -u/--user credential redacted: -u
  and --user as the next word, --user=, a clustered short flag (-su), and the
  credential attached (-uadmin:pw). A word that ends in a period closes the
  command, so prose after \"curl is a CLI.\" is not an argument."
  [^String s]
  (let [n (count s)
        sb (StringBuilder.)]
    (loop [i 0 pending? false]
      (when (< i n)
        (if (Character/isWhitespace (.charAt s i))
          (do (.append sb (.charAt s i)) (recur (inc i) pending?))
          (let [e (ref-shell-word-end s i)
                w (subs s i e)
                [_ head attached] (or (re-matches #"(?s)(--user=)(.*)" w)
                                      (re-matches #"(?s)(-[A-Za-z0-9]*?u)(.+)" w))]
            (cond
              pending? (do (.append sb (ref-redact-credential w)) (recur e false))
              head (do (.append sb (str head (ref-redact-credential attached))) (recur e false))
              (re-matches #"--user|-[A-Za-z0-9]*?u" w) (do (.append sb w) (recur e true))
              (re-matches #"[^'\"]*[A-Za-z0-9][.!?]" w) (.append sb (subs s i))
              :else (do (.append sb w) (recur e false)))))))
    (str sb)))

(defn- ref-redact
  "s with every secret replaced by [redacted:<kind>]; nil stays nil."
  [s]
  (when s
    (let [lower (str/lower-case s)]
      (reduce (fn [text [kind re keep anchors unquoted?]]
                (if-not (some #(str/includes? lower %) anchors)
                  text
                  (str/replace text re
                               (fn [m]
                                 (let [m (if (string? m) [m] m)
                                       whole (first m)
                                       raw (nth m (inc keep) whole)
                                       value raw]
                                   ;; max_tokens: 4000 names a token but is not one (a quoted
                                   ;; number is exempt only below the 6 characters of an
                                   ;; unquoted value), and a value an earlier rule replaced
                                   ;; keeps its more specific kind
                                   (cond
                                     (and unquoted? (< (count value) 6))
                                     whole

                                     (and (= kind "assignment")
                                          (or (and (or unquoted? (< (count value) 6)) (re-matches #"\d+" value))
                                              (re-matches #"\[redacted:[a-z_]+\]" value)))
                                     whole

                                     unquoted?
                                     (str (second m) "[redacted:" kind "]")

                                     (and (= kind "basic") (not (ref-basic-credential? value))) whole

                                     (= kind "curl") (str (second m) (ref-redact-curl-args value))

                                     :else
                                     (str (apply str (take keep (rest m))) "[redacted:" kind "]")))))))
              s ref-rules))))

(deftest redaction-token-formats-and-joined-values
  (testing "token prefixes, also where they start an assignment name (#375)"
    (doseq [[before after]
            [["glpat-abcdefghijklmnopqrst1 x" "[redacted:gitlab] x"]
             ["sk_live_abcdefghijklmnopqrstuvwx" "[redacted:stripe]"]
             ["rk_live_abcdefghijklmnopqrstuvwx" "[redacted:stripe]"]
             ["sk_test_abcdefghijklmnopqrstuvwx" "[redacted:stripe]"]
             ["npm_abcdefghijklmnopqrstuvwxyz0123456789" "[redacted:npm]"]
             ["npm_abcdefghijklmnopqrstuvwxyz0123456789_API_KEY=hunter2secret"
              "[redacted:npm]_API_KEY=[redacted:assignment]"]
             ["glpat-abcdefghijklmnopqrst1_API_KEY = hunter2secret" "[redacted:gitlab] = [redacted:assignment]"]
             ["\"glpat-abcdefghijklmnopqrst1_API_KEY\": \"hunter2secret\""
              "\"[redacted:gitlab]\": \"[redacted:assignment]\""]
             ["glpat-production_API_KEY =   hunter2secret" "glpat-production_API_KEY =   [redacted:assignment]"]
             ["sk_live_production_API_KEY=hunter2secret" "sk_live_production_API_KEY=[redacted:assignment]"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "unquoted values joined across , and ; (#375)"
    (doseq [[before after]
            [["DB_PASSWORD=abc,defghij" "DB_PASSWORD=[redacted:assignment]"]
             ["DB_PASSWORD=abc;defghij;klm" "DB_PASSWORD=[redacted:assignment]"]
             ["PASSWORD=abc;;SECRET=othersecret" "PASSWORD=abc;;SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef;;SECRET=othersecret" "PASSWORD=[redacted:assignment];;SECRET=[redacted:assignment]"]
             ["PASSWORD=abc,defghij,SECRET=othersecret" "PASSWORD=[redacted:assignment],SECRET=[redacted:assignment]"]
             ["PASSWORD=abc;x=y;SECRET=othersecret" "PASSWORD=abc;x=y;SECRET=[redacted:assignment]"]
             ["PASSWORD=abcdef, then more" "PASSWORD=[redacted:assignment], then more"]]]
      (is (= after (redact before)) before)
      (is (= after (redact after)) "redaction is idempotent")))
  (testing "JWTs of any length (#375)"
    (doseq [s [(str "eyJabcdefghijk." (apply str (repeat 5000 "b")) ".abcdefghijk")
               (str "eyJabcdefghijk.abcdefghijk." (apply str (repeat 5000 "c")))
               (str "eyJ" (apply str (repeat 5000 "a")) ".abcdefghijk.abcdefghijk")
               "eyJ-eyJ-eyJabcdefghijk.abcdefghijk.abcdefghijk"]]
      (is (= "[redacted:jwt]" (redact s)))
      (is (= "x [redacted:jwt] y" (redact (str "x " s " y"))))))
  (testing "curl spellings (#371)"
    (doseq [[before after]
            [["curl -u admin\\:pw https://x.io" "curl -u admin\\:[redacted:curl] https://x.io"]
             ["curl \"-u\" admin:pw" "curl \"-u\" admin:[redacted:curl]"]
             ["curl '-u' admin:pw x" "curl '-u' admin:[redacted:curl] x"]
             ["curl -\"u\" admin:pw x" "curl -\"u\" admin:[redacted:curl] x"]
             ["curl \\\n  -u admin:pw https://x.io" "curl \\\n  -u admin:[redacted:curl] https://x.io"]
             ["curl -s \\\n -u admin:pw \\\n https://x.io" "curl -s \\\n -u admin:[redacted:curl] \\\n https://x.io"]
             ["/usr/bin/curl -u admin:pw x" "/usr/bin/curl -u admin:[redacted:curl] x"]
             ["env curl -u admin:pw x" "env curl -u admin:[redacted:curl] x"]
             ["sudo -n curl -u admin:pw x" "sudo -n curl -u admin:[redacted:curl] x"]
             ["sudo env FOO=bar /usr/local/bin/curl -u admin:pw x" "sudo env FOO=bar /usr/local/bin/curl -u admin:[redacted:curl] x"]
             ["curl -o archive.zip. -u admin:pw" "curl -o archive.zip. -u admin:[redacted:curl]"]
             ["curl https://x.io; docker run -u 1000:1000 img" "curl https://x.io; docker run -u 1000:1000 img"]
             ["curl https://x.io | docker run -u 1000:1000 img" "curl https://x.io | docker run -u 1000:1000 img"]
             ["curl https://x.io && docker run -u 1000:1000 img" "curl https://x.io && docker run -u 1000:1000 img"]
             ["curl -u admin:pw;docker run -u 1000:1000 img" "curl -u admin:[redacted:curl];docker run -u 1000:1000 img"]
             ["curl -u admin:pw|jq ." "curl -u admin:[redacted:curl]|jq ."]
             ["curl -u admin:pw&& echo done" "curl -u admin:[redacted:curl]&& echo done"]
             ["curl -u 'a;b:pw;x' https://x.io" "curl -u 'a;b:[redacted:curl]' https://x.io"]
             ["curl is a CLI. docker run -u 1000:1000 img" "curl is a CLI. docker run -u 1000:1000 img"]
             ["echo hi\ncurl -u admin:pw x\ndocker run -u 1000:1000 img" "echo hi\ncurl -u admin:[redacted:curl] x\ndocker run -u 1000:1000 img"]
             ["curl x 2>&1 -u admin:pw" "curl x 2>&1 -u admin:[redacted:curl]"]
             ["SECRET_TOKEN=\\\"p@ss;word1\\\"env curl --user u:pw http://x.io"
              "SECRET_TOKEN=\\\"[redacted:assignment]\\\"env curl --user u:[redacted:curl] http://x.io"]
             ["PASSWORD='a;b'env curl -u u:pw x" "PASSWORD='[redacted:assignment]'env curl -u u:[redacted:curl] x"]
             ["A_TOKEN=abcdef curl -u a:b x" "A_TOKEN=[redacted:assignment] curl -u a:[redacted:curl] x"]]]
      (is (= after (redact before)) (pr-str before))
      (is (= after (redact after)) "redaction is idempotent"))))

(deftest joined-value-ends-at-a-command
  (doseq [[before after]
          [["TOKEN=abcdefgh;curl -u admin:pw https://x.io"
            "TOKEN=[redacted:assignment];curl -u admin:[redacted:curl] https://x.io"]
           ["PASSWORD=abcdefgh;/usr/bin/curl --user u:pw x"
            "PASSWORD=[redacted:assignment];/usr/bin/curl --user u:[redacted:curl] x"]
           ["PASSWORD=abc;defghij\ntail" "PASSWORD=[redacted:assignment]\ntail"]
           ["PASSWORD=p@ss;word1" "PASSWORD=[redacted:assignment]"]]]
    (is (= after (redact before)) (pr-str before))))

(deftest long-value-does-not-hide-the-next-assignment
  (let [long-name (str (apply str (repeat 600 "a")) "PASSWORD")
        out (redact (str "K=" long-name ": hunter2secret"))]
    (is (not (str/includes? out "hunter2secret")) out)))

;; The differential test: for a broad generated set of inputs, what the new
;; redact hides includes every character the reference hides.

(defn- kept-chars
  "The set of indexes of orig that out (orig redacted) keeps, found by aligning
  the text between markers with orig, each at its first place (or, with
  from-end?, its last); nil when out does not align. A text that occurs in a
  hidden stretch too aligns differently each way, so a character counts as
  lost only if both alignments say so."
  [^String orig ^String out from-end?]
  (let [parts (vec (str/split out #"\[redacted:[a-z_]+\]" -1))
        parts (if from-end? (vec (reverse parts)) parts)
        n (count orig)]
    (loop [i 0 pos (if from-end? n 0) kept (transient #{})]
      (if (= i (count parts))
        (persistent! kept)
        (let [^String part (nth parts i)
              len (count part)
              last? (= i (dec (count parts)))
              at (if from-end?
                   (cond (zero? i) (when (.endsWith orig part) (- n len))
                         last? (when (.startsWith orig part) 0)
                         :else (let [at (.lastIndexOf orig part (int (- pos len)))] (when (>= at 0) at)))
                   (cond (zero? i) (when (.startsWith orig part) 0)
                         last? (let [at (- n len)] (when (and (>= at pos) (.startsWith orig part (int at))) at))
                         :else (let [at (.indexOf orig part (int pos))] (when (>= at 0) at))))]
          (when (and at (if from-end? (<= (+ at len) pos) true))
            (recur (inc i) (if from-end? at (+ at len)) (reduce conj! kept (range at (+ at len))))))))))

(defn- gen-cases
  "A deterministic list of strings of the shapes redact deals with."
  []
  (let [rnd (java.util.Random. (long (or (some-> (System/getenv "REDACT_SEED") parse-long) 375)))
        pick (fn [xs] (nth xs (.nextInt rnd (count xs))))
        chars (vec "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")
        word (fn [n] (apply str (repeatedly n #(pick chars))))
        upper (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")
        ;; a value that no kept text of the generated strings repeats
        value #(pick ["hunter2secret" "my secret phrase" "abc,defghij" "Sup3rS3cretPw" "p@ss;word1"
                      "a-b_c.d1234" "123456" "98765" "abcdef" "xyz" "s3cr3t!" "tok_9f8e7d6c5b4a"
                      "with \"inner\" quotes" "semi;colon,comma"])
        names ["PASSWORD" "password" "API_KEY" "api-key" "Secret" "DB_PASSWORD" "access_token" "x.token"
               "private_key" "SECRET_TOKEN" "auth.passwd" "ACCESS-KEY" "apikey" "max_tokens"]
        seps ["=" ":" " = " ": " " :" "=\t" ":=" "  =  " "=  " ":\n  "]
        quotes [["" ""] ["\"" "\""] ["'" "'"] ["`" "`"] ["\\\"" "\\\""] ["\\\\\\\"" "\\\\\\\""]]
        assignment (fn []
                     (let [[nq1 nq2] (pick [["" ""] ["\"" "\""] ["'" "'"] ["\\\"" "\\\""]])
                           [vq1 vq2] (pick quotes)
                           v (value)
                           v (if (and (seq vq1) (str/includes? v "\"") (= vq1 "\"")) "plain value here" v)]
                       (str nq1 (pick names) nq2 (pick seps) vq1 v vq2)))
        json-nest (fn [d]
                    (loop [s (json/write-str {"user" "bob" (pick ["password" "token" "api_key" "note"]) (value)
                                              "n" 3})
                           i 0]
                      (if (< i d) (recur (json/write-str {"payload" s "id" 1}) (inc i)) s)))
        b64 #(.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String %))
        basic (fn []
                (let [cred (b64 (pick ["user:pass1234" "u:p" "admin:hunter2secret" "justauser" "a:b:c"]))
                      h (str "Authorization: Basic " cred)]
                  (pick [h (str "{\"Authorization\": \"Basic " cred "\"}") (str "curl -H '" h "' x\n")
                         (str "{\\\"Authorization\\\":\\\"Basic " cred "\\\"}") (str "authorization:basic " cred)
                         "Authorization: Basic authentication is used" "Basic standard headers"])))
        url (fn []
              (str (pick ["http" "https" "postgres" "redis" "ftp" "git+ssh" "mongodb+srv"]) "://"
                   (pick ["user:Passw0rd!x@" ":pw123456@" "u:p@ss@" "u:abc" "admin:" "a:b@c:d@" ""
                          "user:password=abc@" "u:ok@"])
                   (pick ["db.example.com" "host:5432" "h"])
                   (pick ["" "/path" "/p?x=1&y=2" "?q=a@b" "#frag" "/x@y.z"])))
        curl (fn []
               (let [cred (pick ["admin:hunter2secret" "u:pw" ":pw1234" "a:b:c"])
                     opt (pick [["-u" (pick [cred "admin:'my pass'"])] ["--user" cred] [(str "--user=" cred)] [(str "-u" cred)] ["-su" cred]
                                ["-Lu" cred] [(str "-u '" cred "'")] [(str "-u \"" cred "\"")]])
                     before (pick ["" "" "sudo " "FOO=bar " "sudo FOO=bar " "/usr/bin/curl_" "env "])
                     before (if (= before "/usr/bin/curl_") "/usr/bin/" before)
                     mid (pick ["" "-s " "-sS -L " "-H 'X: y' " "-d 'a b' --retry 3 "])
                     url (pick ["https://x.io" "'https://x.io/?a=1&b=2'" "http://localhost:8080/a"])
                     tail (pick ["" " | jq ." "; echo done" " && echo ok" "\ndocker run -u 1000:1000 img" " 2>&1"])
                     cmd (str before "curl " mid (str/join " " opt) " " url tail)]
                 ;; a command line of its own: old and new differ, by design, where
                 ;; a ; | or & ends the command before a later -u
                 (str (pick [cmd (str "echo $(" cmd ")") (str "x=1 && " cmd) (str "# run\n" cmd)
                             (str "curl " mid url " " (str/join " " opt))])
                      "\n")))
        tokens (fn []
                 (pick [(str "sk-ant-" (word (+ 20 (.nextInt rnd 20))))
                        (str "sk-" (word (+ 15 (.nextInt rnd 30))))
                        (str "sk-proj-" (word 30))
                        (str "ghp_" (word 36)) (str "gho_" (word 31)) (str "github_pat_" (word 50))
                        (str "AKIA" (apply str (repeatedly 16 #(pick upper))))
                        (str "xoxb-" (word 14)) (str "AIza" (word 35))
                        (str "glpat-" (word 20)) (str "sk_live_" (word 24)) (str "rk_live_" (word 24))
                        (str "sk_test_" (word 24)) (str "npm_" (word 36))
                        (str "eyJ" (word (+ 10 (.nextInt rnd 80))) "." (word (+ 10 (.nextInt rnd 200))) "." (word (+ 10 (.nextInt rnd 80))))
                        (str "Bearer " (word (+ 16 (.nextInt rnd 20))))
                        (str "bearer\t" (word 20) "/" (word 5))
                        (str "-----BEGIN RSA PRIVATE KEY-----~" (word 60) "~-----END RSA PRIVATE KEY-----")
                        (str "-----BEGIN PRIVATE KEY-----~" (word 60))
                        (str "key=" "sk-ant-" (word 24)) (str "API_TOKEN=ghp_" (word 36))
                        (str "npm_" (word 36) "_API_KEY=" (value)) (str "glpat-" (word 20) "-TOKEN: " (value))]))
        prose #(pick ["Please change your password soon." "max_tokens: 4000" "token usage was high."
                      "docker run -u 1000:1000 img" "curl is a CLI. docker run -u 1000:1000 img"
                      "see https://example.com/path?q=value for the key" "the secret of success"
                      "http://example.com:8080?e=a@b.c" "Authorization header" "echo curl; x -u a:b"
                      "a=b;c=d" "x: y" "PASSWORD=short" "key: value" "sk-short" "passwords: 12"])
        piece #(pick [(assignment) (assignment) (json-nest (.nextInt rnd 4)) (url) (basic) (curl) (curl)
                      (tokens) (tokens) (prose)])
        join #(pick [" " "\n" ", " "; " " and " "\t" "" "|" " && " "\n\n"])]
    (vec (concat (repeatedly 4000 #(str/join (join) (repeatedly (inc (.nextInt rnd 3)) piece)))
                 (for [n names s seps v ["hunter2secret" "abc,defghij" "123456"]] (str n s v))
                 (for [n names s seps [q1 q2] quotes] (str q1 n q2 s q1 "hunter2secret and more" q2 " tail"))))))

(deftest redaction-hides-what-the-previous-implementation-hid
  (let [cases (gen-cases)
        failures (atom [])
        hid-any (atom 0)]
    (doseq [^String s cases]
      (let [old-out (ref-redact s)
            new-out (redact s)
            lost (fn [from-end?]
                   (let [old-kept (kept-chars s old-out from-end?)
                         new-kept (kept-chars s new-out from-end?)]
                     (when (and old-kept new-kept) [old-kept (seq (remove old-kept new-kept))])))
            [old-left lost-left] (lost false)
            [_ lost-right] (lost true)]
        (cond
          (nil? old-left) (swap! failures conj [:unaligned s old-out new-out])
          (and lost-left lost-right) (swap! failures conj [:less s old-out new-out])
          :else (when (< (count old-left) (count s)) (swap! hid-any inc)))))
    (is (> (count cases) 4000))
    (is (> @hid-any 2000) "the generated inputs have secrets for the reference to hide")
    (is (empty? @failures) (pr-str (take 5 @failures)))))

(deftest redaction-is-linear
  (let [mb 1048576
        rep (fn [x n] (apply str (repeat n x)))
        cases {"repeated sk-ant-" (str (rep "sk-ant-" (quot mb 7)) "x")
               "repeated sk-" (rep "sk-" (quot mb 3))
               "short sk- tokens" (rep "sk-aaaaaaaaaaaaaaaaaaa " (quot mb 23))
               "repeated ghp_" (rep "ghp_" (quot mb 4))
               "repeated AKIA" (rep "AKIA" (quot mb 4))
               "repeated glpat-" (rep "glpat-" (quot mb 6))
               "repeated npm_" (rep "npm_" (quot mb 4))
               "repeated sk_live_" (rep "sk_live_" (quot mb 8))
               "repeated xoxb-" (rep "xoxb-" (quot mb 5))
               "repeated AIza" (rep "AIza" (quot mb 4))
               "repeated private key headers" (rep "-----BEGIN A " (quot mb 13))
               "unterminated private key" (str "-----BEGIN PRIVATE KEY-----" (rep "x" mb))
               "unclosed quote after a name" (rep "token: \"" (quot mb 8))
               "one long unclosed quote" (str "password: \"" (rep "a" mb))
               "unclosed escaped quote" (str "password: \\\"" (rep "\\" mb))
               "backslash run" (str "password:" (rep "\\" mb))
               "nested escapes" (rep "password: \\\\\\\"a\\\\\\\\\\\"" (quot mb 24))
               "separators after a value" (str "PASSWORD=abcdefgh" (rep "," mb))
               "joined segments" (str "PASSWORD=" (rep "a," (quot mb 2)))
               "joined semicolons" (str "PASSWORD=" (rep "abcdefg;" (quot mb 8)))
               "assignment names" (rep "PASSWORD=" (quot mb 9))
               "assignments after a name" (rep "SECRET=a;" (quot mb 9))
               "one long name" (str (rep "a" mb) "SECRET=x")
               "long name with dashes" (str (rep "a-" (quot mb 2)) "SECRET=hunter2secret")
               "many names without values" (rep "token " (quot mb 6))
               "repeated eyJ-" (str (rep "eyJ-" (quot mb 4)) "key")
               "repeated eyJ segments" (rep "eyJabcdefghijk." (quot mb 15))
               "long jwt payload" (str "eyJabcdefghijk." (rep "b" mb) ".abcdefghijk")
               "repeated scheme characters" (str (rep "a+" (quot mb 2)) "://x")
               "repeated scheme starts" (rep "a://" (quot mb 4))
               "many @ in a password" (str "http://u:" (rep "a@" (quot mb 2)) "x")
               "bearer words" (rep "bearer " (quot mb 7))
               "bearer then spaces" (str "bearer" (rep " " mb))
               "basic headers" (rep "authorization: basic " (quot mb 21))
               "curl starts" (rep ";curl " (quot mb 12))
               "curl with a million -s flags" (str "curl " (rep "-s " (quot mb 3)) "-u a:b")
               "curl with many -u" (str "curl " (rep "-u x:y " (quot mb 14)))
               "curl with quoted words" (str "curl " (rep "\"a b\" " (quot mb 12)))
               "curl with an unclosed quote" (str "curl \"" (rep "a " (quot mb 4)))
               "curl continuations" (str "curl " (rep "\\\n" (quot mb 4)) "-u a:b")
               "repeated $(" (str (rep "$(" (quot mb 2)) "curl x")
               "repeated backticks" (str (rep "`" mb) "curl x")
               "repeated pipes" (str (rep "| " (quot mb 2)) "curl x")
               "nested command substitutions"(rep "$(curl " (quot mb 14))
               "curl env words" (str (rep "a=b " (quot mb 4)) "curl")}]
    (doseq [[label s] (sort-by key cases)]
      (let [start (System/nanoTime)
            out (redact s)
            ms (/ (- (System/nanoTime) start) 1e6)]
        (is (string? out))
        ;; A quadratic pass over 1 MB takes minutes; a linear one well under a
        ;; second on a laptop but nearly 2 s on a shared CI runner under older
        ;; Babashka, so the bound leaves room for slow machines.
        (is (< ms 5000) (str label ": " ms " ms"))))))

(defn- on-path? [cmd]
  (some #(.canExecute (io/file % cmd)) (str/split (or (System/getenv "PATH") "") #":")))

(def available?
  "Recall's index needs pod-sqlite (loaded as a babashka pod) and zstd."
  (and (System/getProperty "babashka.version") (on-path? "pod-sqlite") (on-path? "zstd")))

(defmacro deftest-recall
  "A deftest that is skipped, with a note, where recall cannot run."
  [name & body]
  `(deftest ~name
     (if available?
       (do ~@body)
       (println (str "skipping " '~name ": needs Babashka with pod-sqlite and zstd on the PATH")))))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "recall" (make-array java.nio.file.attribute.FileAttribute 0))))

(def an-hour-ago (- (System/currentTimeMillis) 3600000))

(defn- write-jsonl!
  "Write records to f, dated an hour ago so the session is not active."
  [^java.io.File f records]
  (io/make-parents f)
  (spit f (str (str/join "\n" (map json/write-str records)) "\n"))
  (.setLastModified f an-hour-ago))

(def codex-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def zst-id "019b1e96-6935-7a02-a61e-325504b0b833")

(defn- fixture
  "Archives under a temp directory: a Claude session, a Codex rollout and a
  compressed one. {:dir :roots :claude-file}."
  []
  (let [dir (temp-dir)
        claude (io/file dir "claude/proj/c1.jsonl")
        codex (io/file dir (str "codex/2026/11/01/rollout-2026-11-01T00-00-00-" codex-id ".jsonl"))
        zst (io/file dir (str "codex/2026/11/02/rollout-2026-11-02T00-00-00-" zst-id ".jsonl"))]
    (write-jsonl! claude
                  [{"type" "user" "sessionId" "c1" "cwd" "/work/presa" "timestamp" "2026-11-03T10:00:00Z"
                    "message" {"role" "user" "content" "find the flaky subscription test"}}
                   {"type" "assistant" "sessionId" "c1" "timestamp" "2026-11-03T10:00:05Z"
                    "message" {"content" [{"type" "text" "text" "The flaky one is in subscriptions_test."}
                                          {"type" "tool_use" "name" "Bash" "input" {"command" "grep -n listen test"}}]}}
                   {"type" "mystery-record"}])
    (write-jsonl! codex
                  [{"type" "session_meta" "timestamp" "2026-11-01T09:00:00Z" "payload" {"id" codex-id "cwd" "/work/clajent"}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:01Z"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<environment_context>cwd</environment_context>"}]}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:02Z"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "narrow main to the wrappers"}]}}
                   {"type" "response_item" "timestamp" "2026-11-01T09:00:09Z"
                    "payload" {"type" "message" "role" "assistant" "content" [{"type" "output_text" "text" "Done: 23 namespaces removed."}]}}])
    (write-jsonl! zst
                  [{"type" "session_meta" "timestamp" "2026-11-02T08:00:00Z" "payload" {"id" zst-id "cwd" "/work/presa"}}
                   {"type" "response_item" "timestamp" "2026-11-02T08:00:01Z"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "rotate the key sk-ant-abcdefghijklmnopqrstuvwxyz0123"}]}}])
    (let [p (.start (ProcessBuilder. ^java.util.List ["zstd" "-q" "--rm" (str zst)]))]
      (.waitFor p)
      (.setLastModified (io/file (str zst ".zst")) an-hour-ago))
    {:dir dir :claude-file claude
     :roots [{:provider :claude :path (str (io/file dir "claude"))}
             {:provider :codex :path (str (io/file dir "codex"))}]}))

(deftest-recall indexing-and-reading
  (let [{:keys [dir roots claude-file]} (fixture)
        idx (recall/open {:db (str (io/file dir "recall.db")) :roots roots})]
    (try
      (is (= {:indexed 3 :removed 0 :failed 0 :store-failed 0 :failed-total 0 :errors [] :pending 0 :fresh? true} (dissoc (recall/refresh! idx) :records)))
      (testing "a second refresh has nothing to do"
        (is (= 0 (:indexed (recall/refresh! idx)))))
      (testing "sessions, newest first, with ids, working directories and titles"
        (is (= [["c1" :claude "/work/presa" "find the flaky subscription test"]
                [zst-id :codex "/work/presa" "rotate the key [redacted:anthropic]"]
                [codex-id :codex "/work/clajent" "narrow main to the wrappers"]]
               (mapv (juxt :session_id :provider :cwd :title) (recall/sessions idx {}))))
        (is (= [codex-id] (mapv :session_id (recall/sessions idx {:cwd "/work/clajent"}))))
        (is (= ["c1"] (mapv :session_id (recall/sessions idx {:provider :claude})))))
      (testing "search: words and phrases, with the item index for the transcript"
        (let [[hit] (recall/search idx "flaky subscriptions_test" {})]
          (is (= "c1" (get-in hit [:session :session_id])))
          (is (= 1 (:index hit)))
          (is (re-find #"\[flaky\]" (:snippet hit))))
        (is (= [codex-id] (map #(get-in % [:session :session_id]) (recall/search idx "\"23 namespaces\"" {}))))
        (is (empty? (recall/search idx "flaky" {:exclude-session "c1"})))
        (is (empty? (recall/search idx "environment_context" {})) "Codex's injected blocks are not indexed")
        (testing "FTS5 syntax in a query is text"
          (is (empty? (recall/search idx "flaky OR NOT (" {})))))
      (testing "secrets are redacted in the index, not only in output"
        (is (empty? (recall/search idx "abcdefghijklmnopqrstuvwxyz0123" {})))
        (is (seq (recall/search idx "rotate" {}))))
      (testing "transcripts page by item and redact"
        (let [t (recall/transcript idx "c1" {:limit 2})]
          (is (= 3 (:total t)))
          (is (= 1 (:omitted t)) "an unknown record is counted, not dropped silently")
          (is (= [:user :assistant] (mapv :type (:items t))))
          (is (= 2 (:next-offset t))))
        (is (= :tool-call (:type (first (:items (recall/transcript idx "c1" {:offset 2}))))))
        (is (re-find #"\[redacted:anthropic\]" (:text (first (:items (recall/transcript idx (subs zst-id 0 12) {})))))
            "an id prefix finds the session, and a compressed rollout reads"))
      (testing "a changed file is reindexed and a deleted one forgotten"
        (spit claude-file (str (json/write-str {"type" "user" "sessionId" "c1" "timestamp" "2026-11-04T00:00:00Z"
                                                "message" {"role" "user" "content" "one more about websockets"}})
                               "\n")
              :append true)
        (.setLastModified claude-file (+ 5000 (System/currentTimeMillis)))
        (is (= 1 (:indexed (recall/refresh! idx))))
        (is (empty? (recall/search idx "websockets" {})) "a file written just now is active")
        (is (seq (recall/search idx "websockets" {:active? true})))
        (io/delete-file claude-file)
        (is (= 1 (:removed (recall/refresh! idx))))
        (is (empty? (recall/search idx "flaky" {})))
        (is (nil? (recall/find-session idx "c1"))))
      (finally (recall/close! idx)))))

(deftest-recall recall-tools
  (let [{:keys [dir roots]} (fixture)
        p (mcp-recall/part {:db (str (io/file dir "recall.db")) :roots roots})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (is (= ["search" "sessions" "transcript"] (sort (map #(get % "name") (client/list-tools c)))))
      (is (= "c1" (get-in (call "search" {"query" "flaky"}) ["hits" 0 "session" "session_id"])))
      (is (true? (get-in (call "search" {"query" "flaky"}) ["index" "fresh?"])))
      (is (= 1 (count (get (call "sessions" {"provider" "claude"}) "sessions"))))
      (is (= "user" (get-in (call "transcript" {"session" "c1"}) ["items" 0 "type"])))
      (is (get (client/call-tool c "transcript" {"session" "nope"}) "isError"))
      (testing "filters and regex"
        (is (= #{"c1"} (set (map #(get-in % ["session" "session_id"])
                           (get (call "search" {"query" "flak+y" "regex" true}) "hits")))))
        (is (true? (get (call "search" {"query" "flak+y" "regex" true}) "complete")))
        (is (empty? (get (call "sessions" {"since" "2030-01-01"}) "sessions"))))
      (finally (client/close c) ((:close! p))))))

(deftest-recall redaction-happens-before-truncation
  (let [dir (temp-dir)
        file (io/file dir "claude/proj/t1.jsonl")
        ;; a cut inside the password would otherwise remove the @ that marks it
        text (fn [pad] (str (apply str (repeat pad "x")) " https://u:" (apply str (repeat 5000 "P")) "@host/db tail"))]
    (write-jsonl! file (concat
                        (for [[i pad] (map-indexed vector [100 1500 3900])]
                          {"type" "user" "sessionId" "t1" "timestamp" (str "2026-11-03T10:00:0" i "Z")
                           "message" {"role" "user" "content" (text pad)}})))
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (doseq [max-chars [600 2000]
                item (:items (recall/transcript idx "t1" {:max-chars max-chars}))]
          (is (not (str/includes? (:text item) "PPP")) (str max-chars " chars")))
        (is (seq (recall/search idx "host" {})) "the rows are indexed")
        (is (empty? (recall/search idx "PPP" {:regex? true})) "the index holds no part of the password")
        (finally (recall/close! idx))))))

(deftest-recall what-is-not-indexed
  (let [dir (temp-dir)
        child-id "019b1e96-6935-7a02-a61e-325504b0b834"
        child (io/file dir (str "codex/2026/11/03/rollout-2026-11-03T00-00-00-" child-id ".jsonl"))
        claude (io/file dir "claude/proj/c2.jsonl")]
    (write-jsonl! child
                  [{"type" "session_meta" "payload" {"id" child-id "cwd" "/w" "forked_from_id" codex-id
                                                     "subagent_history_start_ordinal" 2
                                                     "source" {"subagent" {"thread_spawn" {"agent_nickname" "x"}}}}}
                   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                                      "content" [{"type" "input_text" "text" "the parent's question"}]}}
                   {"type" "response_item" "payload" {"type" "message" "role" "user"
                                                      "content" [{"type" "input_text" "text" "the child's own task"}]}}])
    (write-jsonl! claude
                  [{"type" "user" "sessionId" "c2" "isMeta" true "message" {"role" "user" "content" "skill body text"}}
                   {"type" "user" "sessionId" "c2" "message" {"role" "user" "content" "what I typed"}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})]
      (try
        (recall/refresh! idx)
        (testing "a forked child's copy of its parent's history is skipped"
          (is (empty? (recall/search idx "parent's" {:subagents? true})))
          (is (seq (recall/search idx "child's" {:subagents? true})))
          (is (= 1 (:inherited (recall/read-session {:provider :codex :path (str child) :root (str dir)})))))
        (testing "a session whose source names a subagent is one"
          (is (empty? (recall/sessions idx {:provider :codex})))
          (is (= [child-id] (mapv :session_id (recall/sessions idx {:provider :codex :subagents? true})))))
        (testing "Claude meta records are kept but not indexed, and do not title the session"
          (is (empty? (recall/search idx "skill" {})))
          (is (= "what I typed" (:title (recall/find-session idx "c2"))))
          (is (true? (:injected? (first (:items (recall/transcript idx "c2" {})))))))
        (finally (recall/close! idx))))))

(deftest-recall titles-without-injected-text
  (let [dir (temp-dir)
        codex-app-id "019b1e96-6935-7a02-a61e-325504b0b835"
        claude (fn [n records] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl")) records))
        user (fn [id text] {"type" "user" "sessionId" id "message" {"role" "user" "content" text}})]
    (claude "c3" [(user "c3" "fix the parser\n\n<system-reminder>\n<session-mentions>[[x]]</session-mentions>\n</system-reminder>")])
    (claude "c4" [(user "c4" "<system-reminder>context</system-reminder>")
                  (user "c4" "the second prompt")
                  {"type" "ai-title" "aiTitle" "Named by Claude Code" "sessionId" "c4"}
                  {"type" "custom-title" "customTitle" "first name" "sessionId" "c4"}
                  {"type" "custom-title" "customTitle" "named by me" "sessionId" "c4"}])
    (claude "c5" [(user "c5" "a prompt") {"type" "ai-title" "aiTitle" "Named by Claude Code" "sessionId" "c5"}])
    (write-jsonl! (io/file dir (str "codex/2026/11/05/rollout-2026-11-05T00-00-00-" codex-app-id ".jsonl"))
                  [{"type" "session_meta" "payload" {"id" codex-app-id "cwd" "/w"}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user"
                               "content" [{"type" "input_text" "text" "<external_codex_apps_open_page>{\"page_id\":null}</external_codex_apps_open_page>"}]}}
                   {"type" "response_item"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "what I asked Codex"}]}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
          title #(:title (recall/find-session idx %))]
      (try
        (recall/refresh! idx)
        (testing "a reminder after the prompt is cut from the title and not indexed"
          (is (= "fix the parser" (title "c3")))
          (is (empty? (recall/search idx "session-mentions" {})))
          (is (seq (recall/search idx "parser" {}))))
        (testing "a user item that is only reminders is injected and titles nothing"
          (is (true? (:injected? (first (:items (recall/transcript idx "c4" {})))))))
        (testing "the last custom-title wins, then the ai-title, then the first prompt"
          (is (= "named by me" (title "c4")))
          (is (= "Named by Claude Code" (title "c5"))))
        (testing "title records are not counted as omitted"
          (is (zero? (:omitted (recall/transcript idx "c4" {})))))
        (testing "Codex's apps page block is injected"
          (is (= "what I asked Codex" (title codex-app-id)))
          (is (empty? (recall/search idx "external_codex_apps_open_page" {}))))
        (finally (recall/close! idx))))))

(deftest-recall an-older-index-is-re-read
  (let [{:keys [dir roots]} (fixture)
        db (str (io/file dir "recall.db"))
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:conn idx) "pragma user_version = 3" [])
    (recall/close! idx)
    (let [idx (recall/open {:db db :roots roots})]
      (try
        (is (= 3 (:indexed (recall/refresh! idx))) "every file is read again")
        (is (= 0 (:indexed (recall/refresh! idx))))
        (finally (recall/close! idx))))))

(deftest-recall a-derivation-change-drops-rows-of-deleted-files
  (let [{:keys [dir roots claude-file]} (fixture)
        db (str (io/file dir "recall.db"))
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    (is (seq (recall/search idx "flaky" {})))
    ((requiring-resolve 'pod.joshrotenberg.sqlite/execute!) (:conn idx) "pragma user_version = 3" [])
    (recall/close! idx)
    (io/delete-file claude-file)
    (let [idx (recall/open {:db db :roots roots})]
      (try
        (is (= {:indexed 2 :removed 1} (select-keys (recall/refresh! idx) [:indexed :removed])))
        (is (empty? (recall/search idx "flaky" {})) "the deleted file's rows are gone")
        (finally (recall/close! idx))))))

(deftest-recall the-index-is-owner-only
  (let [dir (temp-dir)
        db (io/file dir "app/recall.db")
        mode #(java.nio.file.attribute.PosixFilePermissions/toString
               (java.nio.file.Files/getPosixFilePermissions (.toPath ^java.io.File %) (make-array java.nio.file.LinkOption 0)))
        idx (recall/open {:db (str db) :roots []})]
    (try
      (is (= "rw-------" (mode db)))
      (is (= "rwx------" (mode (.getParentFile db))))
      (finally (recall/close! idx)))
    (testing "an existing index is tightened"
      (java.nio.file.Files/setPosixFilePermissions
       (.toPath db) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-r--r--"))
      (recall/close! (recall/open {:db (str db) :roots []}))
      (is (= "rw-------" (mode db))))))

(deftest-recall filters
  (let [dir (temp-dir)
        exec-id "019b1e96-6935-7a02-a61e-325504b0b836"
        claude (fn [n records] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl")) records))
        user (fn [id ts entry text] {"type" "user" "sessionId" id "timestamp" ts "entrypoint" entry
                                     "message" {"role" "user" "content" text}})]
    (claude "old" [(user "old" "2026-10-01T00:00:00Z" "cli" "an old question about parsers")])
    (claude "new" [(user "new" "2026-11-04T12:00:00Z" "claude-desktop" "a new question about parsers, error E1234")])
    (claude "sdk" [(user "sdk" "2026-11-04T13:00:00Z" "sdk-cli" "an automated run about parsers")])
    (write-jsonl! (io/file dir (str "codex/2026/11/04/rollout-2026-11-04T00-00-00-" exec-id ".jsonl"))
                  [{"type" "session_meta" "timestamp" "2026-11-04T14:00:00Z"
                    "payload" {"id" exec-id "cwd" "/w" "source" "exec" "originator" "codex_exec"}}
                   {"type" "response_item" "timestamp" "2026-11-04T14:00:01Z"
                    "payload" {"type" "message" "role" "user" "content" [{"type" "input_text" "text" "codex exec about parsers"}]}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
          ids (fn [rows] (set (map :session_id rows)))
          hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))]
      (try
        (recall/refresh! idx)
        (testing "automated sessions are left out unless asked for, with their origin kept"
          (is (= #{"old" "new"} (ids (recall/sessions idx {}))))
          (is (= #{"old" "new" "sdk" exec-id} (ids (recall/sessions idx {:automated? true}))))
          (is (= #{"old" "new"} (hit-ids (recall/search idx "parsers" {}))))
          (is (= {"sdk" ["sdk-cli" true] exec-id ["exec" true] "new" ["claude-desktop" false]}
                 (into {} (keep (fn [r] (when (#{"sdk" exec-id "new"} (:session_id r))
                                          [(:session_id r) [(:origin r) (:automated r)]])))
                       (recall/sessions idx {:automated? true})))))
        (testing "since and until bound the last event"
          (is (= #{"new"} (ids (recall/sessions idx {:since "2026-11-01"}))))
          (is (= #{"old"} (ids (recall/sessions idx {:until "2026-11-01"}))))
          (is (= #{"old" "new"} (ids (recall/sessions idx {:since "3650d"})))))
        (testing "an active session is left out unless asked for"
          (.setLastModified (io/file dir "claude/proj/new.jsonl") (System/currentTimeMillis))
          (recall/refresh! idx)
          (is (= #{"old"} (ids (recall/sessions idx {}))))
          (is (= #{"old" "new"} (ids (recall/sessions idx {:active? true})))))
        (testing "regex search"
          (let [hits (recall/search idx "E\\d{4}" {:regex? true :active? true})]
            (is (= #{"new"} (hit-ids hits)))
            (is (re-find #"\[E1234\]" (:snippet (first hits))))
            (is (true? (:complete? (meta hits)))))
          (is (= #{"old"} (hit-ids (recall/search idx "OLD question" {:regex? true}))) "case-insensitive")
          (is (thrown-with-msg? Exception #"invalid regex" (recall/search idx "(" {:regex? true}))))
        (finally (recall/close! idx))))))

(deftest-recall runs-started-inside-the-desktop-app-are-automated
  (let [dir (temp-dir)
        claude (fn [n turn-origin] (write-jsonl! (io/file dir (str "claude/proj/" n ".jsonl"))
                                                 [{"type" "user" "sessionId" n "timestamp" "2026-11-05T10:00:00Z"
                                                   "entrypoint" "claude-desktop" "promptSource" "sdk" "turnOrigin" turn-origin
                                                   "message" {"role" "user" "content" (str "prompt of " n)}}]))]
    (claude "typed" "human")
    (claude "scripted" "sdk")
    ;; a typed first prompt, then a scripted follow-up: launched by a person
    (write-jsonl! (io/file dir "claude/proj/mixed.jsonl")
                  [{"type" "user" "sessionId" "mixed" "isMeta" true "turnOrigin" "sdk"
                    "message" {"role" "user" "content" "injected skill body"}}
                   {"type" "user" "sessionId" "mixed" "entrypoint" "claude-desktop" "turnOrigin" "human"
                    "message" {"role" "user" "content" "what I typed"}}
                   {"type" "user" "sessionId" "mixed" "turnOrigin" "sdk"
                    "message" {"role" "user" "content" "a scripted follow-up"}}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (is (= #{"typed" "mixed"} (set (map :session_id (recall/sessions idx {})))))
        (is (= #{"typed" "scripted" "mixed"} (set (map :session_id (recall/sessions idx {:automated? true})))))
        (is (= {"typed" "human" "scripted" "sdk" "mixed" "human"}
               (into {} (map (juxt :session_id :turn_origin)) (recall/sessions idx {:automated? true})))
            "the first real prompt decides, and the evidence is kept")
        (finally (recall/close! idx))))))

(deftest-recall messages-typed-during-a-turn-are-searchable
  (let [dir (temp-dir)]
    (write-jsonl! (io/file dir "claude/proj/q.jsonl")
                  [{"type" "user" "sessionId" "q" "turnOrigin" "human" "message" {"role" "user" "content" "start the review"}}
                   {"type" "attachment" "sessionId" "q"
                    "attachment" {"type" "queued_command" "commandMode" "prompt" "prompt" "also check the websocket path"}}
                   {"type" "attachment" "sessionId" "q" "attachment" {"type" "total_tokens_reminder" "content" "tokens used"}}
                   {"type" "api-request" "sessionId" "q"}
                   {"type" "atis-latch" "sessionId" "q"}])
    (let [idx (recall/open {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
      (try
        (recall/refresh! idx)
        (is (seq (recall/search idx "websocket" {})) "the queued message is indexed")
        (is (empty? (recall/search idx "tokens" {})) "other attachments are not")
        (let [t (recall/transcript idx "q" {})]
          (is (= [:user :user] (mapv :type (:items t))))
          (is (zero? (:omitted t)) "bookkeeping records are not counted as omitted"))
        (finally (recall/close! idx))))))

(deftest automated-origins
  (is (true? (recall/automated? :claude "sdk-cli")))
  (is (true? (recall/automated? :claude "claude-desktop" "sdk")))
  (is (false? (recall/automated? :claude "claude-desktop" "human")))
  (is (false? (recall/automated? :claude nil nil)))
  (is (true? (recall/automated? :codex "exec")))
  (is (false? (recall/automated? :codex "vscode" "sdk"))))

(deftest roots-from-the-environment
  (is (= ["/c/projects" "/x/sessions" "/x/archived_sessions"]
         (mapv :path (recall/default-roots "/h" {"CLAUDE_CONFIG_DIR" "/c" "CODEX_HOME" "/x"}))))
  (is (= ["/h/.claude/projects" "/h/.codex/sessions" "/h/.codex/archived_sessions"]
         (mapv :path (recall/default-roots "/h" {})))))

(deftest regex-literals
  (testing "runs every match must contain, lowercased"
    (is (= ["presa" "part"] (recall/regex-literals "presa\\.part")))
    (is (= ["clajent"] (recall/regex-literals "(?i)Clajent")))
    (is (= ["hello_world"] (recall/regex-literals "[xyz]hello_world+"))))
  (testing "nothing optional or alternative"
    (is (= [] (recall/regex-literals "foo|bar")))
    (is (= ["colo" "scheme"] (recall/regex-literals "colou?r scheme")))
    (is (= ["defg"] (recall/regex-literals "(abc)?defg")))
    (is (= [] (recall/regex-literals "E\\d{4}x{9}")))))

(defn- zstd-compress!
  "Replace f (a .jsonl.zst) with the compressed records."
  [^java.io.File f records]
  (let [plain (io/file (str f ".plain"))]
    (spit plain (str (str/join "\n" (map json/write-str records)) "\n"))
    (.waitFor (.start (ProcessBuilder. ^java.util.List ["zstd" "-qf" "-o" (str f) (str plain)])))
    (.delete plain)))

(defn- user-record [id text]
  {"type" "user" "sessionId" id "timestamp" "2026-11-04T12:00:00Z"
   "message" {"role" "user" "content" text}})

(deftest-recall corrupt-files-are-reported-and-not-retried
  (let [dir (temp-dir)
        good (io/file dir "claude/proj/good.jsonl")
        zst (io/file dir "codex/2026/11/02/broken.jsonl.zst")
        roots [{:provider :claude :path (str (io/file dir "claude"))}
               {:provider :codex :path (str (io/file dir "codex"))}]
        idx (recall/open {:db (str (io/file dir "recall.db")) :roots roots})]
    (write-jsonl! good [(user-record "good" "a readable session")])
    (io/make-parents zst)
    (spit zst "this is not zstd data")
    (.setLastModified zst an-hour-ago)
    (try
      (let [r (recall/refresh! idx)]
        (is (= {:indexed 1 :failed 1 :failed-total 1 :pending 0 :fresh? false}
               (select-keys r [:indexed :failed :failed-total :pending :fresh?])))
        (is (= ["zstd-failed"] (map :kind (:errors r))))
        (testing "listed sessions leave the failed file out"
          (is (= ["good"] (mapv :session_id (recall/sessions idx {}))))))
      (testing "an unchanged failed file is not read again, and keeps the status not fresh"
        (let [r2 (recall/refresh! idx)]
          (is (= {:indexed 0 :failed 0 :failed-total 1 :fresh? false}
                 (select-keys r2 [:indexed :failed :failed-total :fresh?])))))
      (testing "a changed file is retried"
        (zstd-compress! zst [(user-record "fixed" "now readable")])
        (.setLastModified zst (- an-hour-ago 1000))
        (let [r3 (recall/refresh! idx)]
          (is (= {:indexed 1 :failed 0 :failed-total 0 :fresh? true}
                 (select-keys r3 [:indexed :failed :failed-total :fresh?]))))
        (is (= 2 (count (recall/sessions idx {})))))
      (finally (recall/close! idx)))))

(deftest-recall permission-denied-file-is-a-failed-file
  (let [dir (temp-dir)
        bad (io/file dir "claude/proj/bad.jsonl")
        idx (recall/open {:db (str (io/file dir "recall.db"))
                          :roots [{:provider :claude :path (str (io/file dir "claude"))}]})]
    (write-jsonl! bad [(user-record "bad" "an unreadable session")])
    (.setReadable bad false)
    (try
      (if (.canRead bad)
        (println "skipping the permission test: files are readable here (running as root?)")
        (let [r (recall/refresh! idx)]
          (is (= {:failed 1 :failed-total 1 :fresh? false} (select-keys r [:failed :failed-total :fresh?])))
          (is (= ["FileNotFoundException"] (map :kind (:errors r))))))
      (finally (.setReadable bad true) (recall/close! idx)))))

(deftest-recall a-store-error-is-not-a-read-failure
  (let [dir (temp-dir)
        f (io/file dir "claude/proj/s.jsonl")
        idx (recall/open {:db (str (io/file dir "recall.db"))
                          :roots [{:provider :claude :path (str (io/file dir "claude"))}]})
        real @#'recall/store!
        thrown (atom false)]
    (write-jsonl! f [(user-record "s1" "first version of the session")])
    (try
      (recall/refresh! idx)
      (spit f (str (json/write-str (user-record "s1" "second version of the session")) "\n"))
      (.setLastModified f (- an-hour-ago 1000))
      (with-redefs [recall/store! (fn [& args]
                                    (if (compare-and-set! thrown false true)
                                      (throw (ex-info "disk I/O error" {}))
                                      (apply real args)))]
        (let [r (recall/refresh! idx)]
          (is (= {:indexed 0 :failed 0 :store-failed 1 :failed-total 0 :fresh? false}
                 (select-keys r [:indexed :failed :store-failed :failed-total :fresh?])))
          (is (= ["store-failed"] (map :kind (:errors r))))
          (testing "the file's existing records are left alone"
            (is (= 1 (count (recall/search idx "first" {})))))
          (testing "the next refresh retries it"
            (let [r2 (recall/refresh! idx)]
              (is (= {:indexed 1 :failed 0 :store-failed 0 :fresh? true}
                     (select-keys r2 [:indexed :failed :store-failed :fresh?])))
              (is (= 1 (count (recall/search idx "second" {}))))
              (is (= 0 (count (recall/search idx "first" {}))))))))
      (finally (recall/close! idx)))))

(deftest-recall zstd-failing-mid-file-is-a-failed-file
  (let [{:keys [roots]} (fixture)
        zst (first (filter #(str/ends-with? (:path %) ".zst") (recall/archive-files roots)))
        f (io/file (:path zst))
        whole (java.nio.file.Files/readAllBytes (.toPath f))]
    (is (= 1 (count (:items (recall/read-session zst)))) "an intact file reads")
    (with-open [o (java.io.FileOutputStream. f)]
      (.write o whole 0 (- (count whole) 6)))
    (is (thrown-with-msg? Exception #"zstd exited" (recall/read-session zst))
        "a truncated stream is an error, not a short session")))

(defn- options-fixture
  "Four Claude sessions: interactive, subagent, automated, and an old one."
  []
  (let [dir (temp-dir)
        write (fn [n records mtime]
                (let [f (io/file dir (str "claude/proj/" n ".jsonl"))]
                  (write-jsonl! f records)
                  (.setLastModified f mtime)))
        user (fn [id entry text extra] (merge {"type" "user" "sessionId" id "timestamp" "2026-11-04T12:00:00Z"
                                               "entrypoint" entry "message" {"role" "user" "content" text}}
                                              extra))]
    (write "human" [(user "human" "cli" "interactive talk about widgets" {})] an-hour-ago)
    (write "sub" [(user "sub" "cli" "subagent talk about widgets" {"isSidechain" true "agentId" "sub"})] an-hour-ago)
    (write "auto" [(user "auto" "sdk-cli" "automated talk about widgets" {})] an-hour-ago)
    (write "old" [(user "old" "cli" "ancient talk about widgets" {})] (- (System/currentTimeMillis) (* 40 86400000)))
    {:dir dir :db (str (io/file dir "recall.db"))
     :roots [{:provider :claude :path (str (io/file dir "claude"))}]}))

(deftest-recall index-options
  (let [{:keys [db roots]} (options-fixture)
        open #(recall/open (merge {:db db :roots roots} %))
        ids (fn [rows] (set (map :session_id rows)))
        hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))
        all {:subagents? true :automated? true}
        with-idx (fn [opts f] (let [idx (open opts)] (try (f idx) (finally (recall/close! idx)))))]
    (testing "everything is indexed by default"
      (with-idx {} (fn [idx]
                     (recall/refresh! idx)
                     (is (= #{"human" "sub" "auto" "old"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d"))))))))
    (testing "turning options on removes records on the next refresh; files stay listed and readable"
      (with-idx {:index-subagents? false :index-automated? false :max-age-days 30}
        (fn [idx]
          (let [r (recall/refresh! idx)]
            (is (= 0 (:failed r))))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
          (is (= #{"human" "sub" "auto" "old"} (ids (recall/sessions idx (assoc all :since "3650d")))))
          (is (= "subagent talk about widgets" (:text (first (:items (recall/transcript idx "sub" {}))))))
          (is (= 1 (:total (recall/transcript idx "auto" {}))))
          (is (= :vacuumed (recall/vacuum! idx)))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
          (testing "search says what is not indexed"
            (is (re-find #"subagent and automated sessions are not indexed"
                         (:note (meta (recall/search idx "widgets" all)))))
            (is (nil? (:note (meta (recall/search idx "widgets" {}))))))
          (testing "each option alone"
            nil))))
    (testing "options one at a time"
      (doseq [[opts expected]
              [[{:index-subagents? false} #{"human" "auto" "old"}]
               [{:index-automated? false} #{"human" "sub" "old"}]
               [{:max-age-days 30} #{"human" "sub" "auto"}]]]
        (with-idx opts (fn [idx]
                         (recall/refresh! idx)
                         (is (= expected (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))) (str opts))))))
    (testing "widening the options indexes the files again"
      (with-idx {} (fn [idx]
                     (is (= 1 (:indexed (recall/refresh! idx))) "only the file left out by the last options is read")
                     (is (= #{"human" "sub" "auto" "old"} (hit-ids (recall/search idx "widgets" (assoc all :since "3650d")))))
                     (is (= 0 (:indexed (recall/refresh! idx)))))))))

(deftest-recall index-options-through-the-tools
  (let [{:keys [db roots]} (options-fixture)
        p (mcp-recall/part {:db db :roots roots :index-subagents? false})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (is (re-find #"subagent sessions are not indexed" (get (call "search" {"query" "widgets" "include_subagents" true}) "note")))
      (is (nil? (get (call "search" {"query" "widgets"}) "note")))
      (finally (client/close c) ((:close! p))))))

(deftest-recall options-apply-to-invalidated-rows-and-exhausted-budgets
  (let [{:keys [db roots]} (options-fixture)
        hit-ids (fn [hits] (set (map #(get-in % [:session :session_id]) hits)))
        all {:subagents? true :automated? true :since "3650d"}
        idx (recall/open {:db db :roots roots})]
    (recall/refresh! idx)
    (recall/close! idx)
    (let [idx (recall/open {:db db :roots roots :index-subagents? false :index-automated? false :max-age-days 30})]
      (try
        ;; a derivation change, as `open` does for an older index
        ((resolve 'clajent.recall/x!) idx "update files set mtime = -1")
        (let [r (recall/refresh! idx {:budget-ms 0})]
          (is (= 4 (:pending r)) "the budget ran out before any rebuild")
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" all)))
              "excluded sessions are not searchable while their rebuild is pending"))
        (let [r (recall/refresh! idx)]
          (is (= {:pending 0 :fresh? true} (select-keys r [:pending :fresh?])))
          (is (= #{"human"} (hit-ids (recall/search idx "widgets" all)))))
        (finally (recall/close! idx))))))

(deftest-recall failures-are-visible-through-the-tools
  (let [dir (temp-dir)
        zst (io/file dir "codex/2026/11/02/broken.jsonl.zst")
        _ (do (write-jsonl! (io/file dir "claude/proj/good.jsonl") [(user-record "good" "a readable session")])
              (io/make-parents zst)
              (spit zst "this is not zstd data")
              (.setLastModified zst an-hour-ago))
        p (mcp-recall/part {:db (str (io/file dir "recall.db"))
                            :roots [{:provider :claude :path (str (io/file dir "claude"))}
                                    {:provider :codex :path (str (io/file dir "codex"))}]})
        c (client/connect (client/in-process (server/server {:name "t" :version "1" :tools (:tools p)})))
        call (fn [tool args] (get (client/call-tool c tool args) "structuredContent"))]
    (try
      (testing "the pass that finds the failure reports it"
        (let [index (get (call "search" {"query" "readable"}) "index")]
          (is (= false (get index "fresh?" (get index "fresh"))))
          (is (= 1 (get index "failed")))
          (is (= 1 (get index "failed-total" (get index "failed_total"))))
          (is (= ["zstd-failed"] (map #(get % "kind") (get index "errors"))))))
      (testing "later calls still show the cached failure"
        (let [index (get (call "sessions" {}) "index")]
          (is (= false (get index "fresh?" (get index "fresh"))))
          (is (= 1 (get index "failed-total" (get index "failed_total"))))))
      (finally (client/close c) ((:close! p))))))
