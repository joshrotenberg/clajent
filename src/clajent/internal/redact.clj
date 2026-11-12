(ns clajent.internal.redact
  "Secrets in transcript text replaced by [redacted:<kind>] before an agent
  reads them. The rules and their order are trovador's (src/redact.rs): the
  more specific shapes run first, so an Anthropic key is not reported as an
  OpenAI one."
  (:require [clojure.string :as str]))

(defn- assign-start-with
  "An assignment start whose name is scanned with name-quant (possessive)."
  [name-quant]
  (let [word "(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)"]
    ;; The name starts where the previous character is not a name character and
    ;; runs possessively up to the first secret word, so a long name is scanned
    ;; once, not from every boundary inside it.
    (str "(?<![A-Z0-9_.-])(?:(?!" word ")[A-Z0-9_.-])" name-quant word "[A-Z0-9_.-]" name-quant "(?:\\\\*[\"'])?\\s*[=:]")))

(def ^:private assign-start
  "The start of an assignment, case-insensitive (the pattern using it carries
  (?i)): a name with a secret word, its optional (possibly escaped) quote, the
  separator."
  (assign-start-with "*+"))

(def ^:private assign-start-near
  "assign-start with each name part capped, for look-aheads: one start does a
  fixed amount of work."
  (assign-start-with "{0,200}+"))

(def ^:private assign-name
  (str "(?i)(" assign-start "\\s*)"))

(def ^:private name-guard
  "A token is not followed by the rest of an assignment name and its separator
  (glpat-production_API_KEY =...): at most 64 name characters, optional
  whitespace, an optional (possibly escaped) quote, then = or :. Bounded."
  "(?![A-Za-z0-9_.-]{0,64}+\\s{0,8}+(?:\\\\*+[\"'])?+\\s{0,8}+[=:])")

(def ^:private rules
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
   ;; a token is not followed by the rest of a name and = or :, or it is the start
   ;; of an assignment name (glpat-production_API_KEY=...) for the assignment rule
   ["stripe" (re-pattern (str "\\b(?:sk_live_|rk_live_|sk_test_)[A-Za-z0-9]{16,}+"
     name-guard)) 0 ["sk_live_" "rk_live_" "sk_test_"]]
   ["gitlab" (re-pattern (str "\\bglpat-[A-Za-z0-9_-]{16,}+"
     name-guard)) 0 ["glpat-"]]
   ["npm" (re-pattern (str "\\bnpm_[A-Za-z0-9]{16,}+"
     name-guard)) 0 ["npm_"]]
   ;; a start only where the previous character is not a word character; the
   ;; segments are capped and possessive, so each start scans a bounded run
   ["jwt" #"(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{10,500}+\.[A-Za-z0-9_-]{10,500}+\.[A-Za-z0-9_-]{10,4000}+" 0 ["eyj"]]
   ["bearer" #"(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{16,})" 1 ["bearer"]]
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
   ;; credentials are redacted by redact-curl-args
   ["curl" #"(?im)((?:^|[|;&`]|\$\()[ \t]*+(?:sudo[ \t]++)?(?:[A-Za-z_][A-Za-z0-9_]*+=[^\s;|&`]*+[ \t]++)*+curl(?=\s|\z))([^\n]*+)" 1 ["curl"]]
   ;; Quoted values: (escaped character | any character but the closing quote),
   ;; on one line, up to the closing quote or the end of the line, so an unclosed
   ;; quote redacts to the end of the line. The name may be quoted, and the
   ;; quotes escaped, as in JSON tool arguments.
   ["assignment" (re-pattern (str assign-name "([\"'`])((?:\\\\.?+|(?!\\2)[^\\\\\\n\\r])++)")) 2
    ["secret" "token" "passw" "key"]]
   ;; JSON in JSON, at any depth: the delimiters are backslashes and a quote,
   ;; and the value closes at the same delimiter not preceded by a backslash
   ["assignment" (re-pattern (str assign-name "(\\\\+)([\"'`])((?:(?!(?<!\\\\)\\2\\3)[^\\n\\r])++)")) 3
    ["secret" "token" "passw" "key"]]
   ;; The run of characters up to whitespace or a quote; redact trims it in code
   ;; (trim-unquoted), so no group is repeated over a long value.
   ;; The value ends before a , or ; run that starts another assignment, which the
   ;; scan then finds.
   ["assignment" (re-pattern (str assign-name "([^\\s\"'`,;\\\\](?:(?![,;]{1,8}+" assign-start-near ")[^\\s\"'`\\\\])*+)")) 1
    ["secret" "token" "passw" "key"] :unquoted]])

(defn- trim-unquoted
  "The part of run that is the value: separators (, ;) inside one token belong
  to it; trailing punctuation, and anything after a doubled separator, do not."
  [^String run]
  (let [n (count run)
        sep? (fn [i] (let [c (.charAt run i)] (or (= c \,) (= c \;))))]
    (subs run 0 (or (first (filter #(and (sep? %) (or (= (inc %) n) (sep? (inc %))))
                                   (range 1 n)))
                    n))))

(defn- basic-credential?
  "Whether s is base64 that decodes to text containing a colon (user:password)."
  [s]
  (try (boolean (some #(= 58 %) (.decode (java.util.Base64/getDecoder) ^String s)))
       (catch IllegalArgumentException _ false)))

(defn- shell-word-end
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

(defn- redact-credential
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

(defn- redact-curl-args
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
          (let [e (shell-word-end s i)
                w (subs s i e)
                [_ head attached] (or (re-matches #"(?s)(--user=)(.*)" w)
                                      (re-matches #"(?s)(-[A-Za-z0-9]*?u)(.+)" w))]
            (cond
              pending? (do (.append sb (redact-credential w)) (recur e false))
              head (do (.append sb (str head (redact-credential attached))) (recur e false))
              (re-matches #"--user|-[A-Za-z0-9]*?u" w) (do (.append sb w) (recur e true))
              (re-matches #"[^'\"]*[A-Za-z0-9][.!?]" w) (.append sb (subs s i))
              :else (do (.append sb w) (recur e false)))))))
    (str sb)))

(defn redact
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
                                       value (if unquoted? (trim-unquoted raw) raw)]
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
                                     (str (second m) "[redacted:" kind "]" (subs raw (count value)))

                                     (and (= kind "basic") (not (basic-credential? value))) whole

                                     (= kind "curl") (str (second m) (redact-curl-args value))

                                     :else
                                     (str (apply str (take keep (rest m))) "[redacted:" kind "]")))))))
              s rules))))
