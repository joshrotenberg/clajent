(ns clajent.internal.redact
  "Secrets in transcript text replaced by [redacted:<kind>] before an agent
  reads them.

  Private key blocks, then provider tokens and JWTs, are found first and
  masked in a working copy of the text (as the old chain of rules replaced
  them with markers), so a token's characters cannot continue into a name or a
  scheme. Then one tokenizing scanner walks the masked text, and each token it
  finds (a name=value or name: value pair with its quoted, escaped or joined
  value, a URL's password, a Bearer or Basic credential, a curl command's
  shell words) is decided on its own and recorded as a span; the spans are
  merged at the end, so a token prefix cannot swallow the name of an
  assignment, nor a joined value the next one. Every scan is anchored at the
  token it decides, never restarted from each character, and the pieces that
  could rescan their input (a JWT's segments, a curl line's words) remember
  where they stopped, so the time is linear in the text."
  (:require [clojure.string :as str])
  (:import (java.util ArrayList)
           (java.util.regex Matcher Pattern)))

(def ^:private secret-word
  "(?i:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)")

(def ^:private token-kinds
  ["anthropic" "openai" "github" "aws" "slack" "google" "gitlab" "stripe" "npm"])

(def ^:private name-end-re #"[_.-]|(?:\\*[\"'])?\s*[=:]|[A-Za-z0-9+.-]{0,40}://")

(def ^:private anthropic-re #"sk-ant-[A-Za-z0-9_-]{20,}")

(def ^:private anthropic-alt
  ;; The only token that can start inside a word.
  "(?<anthropic>sk-ant-[A-Za-z0-9_-]{20,})")

(def ^:private token-alts
  ;; The more specific shapes come first, so an Anthropic key is not reported
  ;; as an OpenAI one. Every token is a run of name characters.
  (str "(?<openai>\\bsk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{20,})"
       "|(?<github>\\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}))"
       "|(?<aws>\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b)"
       "|(?<slack>\\bxox[abposr]-[A-Za-z0-9-]{10,})"
       "|(?<google>\\bAIza[0-9A-Za-z_-]{35})"
       "|(?<gitlab>(?<![A-Za-z0-9])glpat-[A-Za-z0-9_-]{20,})"
       "|(?<stripe>(?<![A-Za-z0-9])(?:sk_live|rk_live|sk_test)_[A-Za-z0-9]{20,})"
       "|(?<npm>(?<![A-Za-z0-9])npm_[A-Za-z0-9]{20,})"))

(def ^:private jwt-alt
  ;; Zero-width, at the start of a run of base64url characters followed by two
  ;; more dot-separated runs: the scanner then finds the first eyJ in the first
  ;; run. A run is read once here, not from every eyJ inside it.
  (str "(?<jwt>(?<![A-Za-z0-9_-])(?=(?<jrun>[A-Za-z0-9_-]*+)\\.[A-Za-z0-9_-]{10,}+"
       "\\.(?<jtail>[A-Za-z0-9_-]{10,}+)))"))

(def ^:private master-re
  ;; A curl command can start at any separator; everything else starts where the previous character is not a
  ;; letter or digit, so a lookbehind turns most positions away before the
  ;; other alternatives run.
  (re-pattern
   (str
    ;; a curl command at command position: its optional wrappers (sudo, env),
    ;; NAME=value words (a value, up to 64 characters so a failed attempt is cheap,
    ;; may hold a ;: it can be a quoted secret that an assignment hides) and path, up to the word curl
    "(?<curl>(?:(?m:^)|[|;&`]|\\$\\()[ \\t]*+"
    "(?:(?:sudo|env)(?:[ \\t]++-[^\\s;|&`]*+)*+[ \\t]++){0,3}+"
    "(?:[A-Za-z_][A-Za-z0-9_]*+=[^\\s|&`]{0,64}+[ \\t]++)*+"
    "(?:[^\\s;|&`'\"/(]*+/)*+curl(?=\\s|\\z))"
    "|(?<![A-Za-z0-9])(?:"
    ;; a name with a secret word, its optional (possibly escaped) quote, the
    ;; separator. The name is the whole run of name characters, so it is read
    ;; once, from where the run starts (a secret word starts with one of
    ;; S T P A, the only characters at which it is looked for).
    "(?<asg>(?<![A-Za-z0-9_.-])(?<aname>(?:(?![SsTtPpAa])[A-Za-z0-9_.-]|(?!" secret-word ")[SsTtPpAa])*+"
    secret-word "[A-Za-z0-9_.-]*+)(?:\\\\*[\"'])?\\s*[=:]\\s*)"
    ;; userinfo cannot contain / ? or #, and the authority ends at the first of
    ;; them; the user may be empty, the password may contain @ (an @ followed by
    ;; another @ in the same run). The scheme starts only where the previous
    ;; character is not a scheme character, and the quantifiers are possessive.
    "|(?<url>(?i:(?<![A-Za-z0-9+.-])[a-z][a-z0-9+.-]*+://[^\\s/:@\"'`?#]*+:)"
    "(?<upw>(?:[^\\s/?#\"'`@]++|@(?=[^@\\s/?#\"'`]*+@))++)"
    "(?=@[^@\\s/?#\"'`]*+(?:[/?#\\s\"'`]|\\z)))"
    "|(?<bearer>(?i:\\bbearer)\\s++(?=[A-Za-z0-9._~+/=-]{16}))"
    "|(?<basic>(?i:\\bauthorization)(?:\\\\*[\"'])?\\s*:\\s*(?:\\\\*[\"'])?(?i:basic)\\s++(?=[A-Za-z0-9+/]))"
    ")")))

(def ^:private tokens-re
  (re-pattern (str anthropic-alt "|(?<![A-Za-z0-9])(?:" token-alts "|" jwt-alt ")")))

(def ^:private private-key-begin #"-----BEGIN [A-Z ]*PRIVATE KEY-----")

(def ^:private private-key-end #"-----END [A-Z ]*PRIVATE KEY-----")

(def ^:private bearer-value #"[A-Za-z0-9._~+/=-]++")

;; the credential is base64 that decodes to user:password, so "Authorization:
;; Basic authentication is used" is prose (checked with basic-credential?)
(def ^:private basic-value #"[A-Za-z0-9+/]++={0,2}(?![A-Za-z0-9+/=])")

(def ^:private value-re
  ;; The value after a separator, one of: a quoted value (escape pair or any
  ;; character but the closing quote, on one line, to the closing quote or the
  ;; end of the line, so an unclosed quote redacts to the end of the line); a
  ;; value in JSON in JSON, at any depth, whose delimiters are backslashes and
  ;; a quote and which closes at the same delimiter not preceded by a
  ;; backslash; or a run up to whitespace, a quote, , or ;, joined across a
  ;; single , or ; to the next run unless that run starts another assignment.
  (re-pattern
   (str "(?<q>[\"'`])(?<qbody>(?:\\\\.?+|(?!\\k<q>)[^\\\\\\n\\r])++)"
        "|(?<bs>\\\\+)(?<eq>[\"'`])(?<ebody>(?:(?!(?<!\\\\)\\k<bs>\\k<eq>)[^\\n\\r])++)"
        "|(?<ubody>[^\\s\"'`,;\\\\]++"
        "(?:(?:,|;(?![A-Za-z0-9_./-]++[ \\t]++\\S))(?=[^\\s\"'`,;\\\\])(?![A-Za-z0-9_.-]++[=:])[^\\s\"'`,;\\\\]++)*+)")))

(def ^:private marker-re #"\[redacted:[a-z_]+\]")

(def ^:private boring-re
  ;; Words with nothing in them to decide (no quote, backslash, u, separator or
  ;; sentence end), skipped natively; a word is only skipped whole.
  #"(?:[^\S\n]++|[^\s'\"\\;|&u]++(?<![.!?])(?=\s|\z))*+")

(def ^:private word-re
  ;; one shell word: quotes and backslashes respected, an unclosed quote
  ;; running to the end
  #"(?s)(?<ws>[^\S\n]++)|(?<nl>\n)|(?<word>(?:[^\s'\"\\;|&]++|(?<=[<>])&|&(?=>)|\\.?+|'[^']*+(?:'|\z)|\"(?:[^\"\\]++|\\.?+)*+(?:\"|\z))++)|(?<sep>[;|&])")

(defn- basic-credential?
  "Whether s is base64 that decodes to text containing a colon (user:password)."
  [s]
  (try (boolean (some #(= 58 %) (.decode (java.util.Base64/getDecoder) ^String s)))
       (catch IllegalArgumentException _ false)))

(defn- unquote-word
  "The text a shell passes for the raw word w: quotes removed, backslashes
  resolved, a backslash-newline gone."
  [^String w]
  (if-not (re-find #"['\"\\]" w)
    w
    (let [n (count w)
          sb (StringBuilder.)]
      (loop [i 0 q nil]
        (when (< i n)
          (let [c (.charAt w i)]
            (cond
              (and (= c \\) (not= q \'))
              (do (when (< (inc i) n)
                    (let [d (.charAt w (inc i))]
                      (when (not= d \newline) (.append sb d))))
                  (recur (+ i 2) q))

              (and (nil? q) (or (= c \') (= c \"))) (recur (inc i) c)
              (= c q) (recur (inc i) nil)
              :else (do (.append sb c) (recur (inc i) q))))))
      (str sb))))

(defn- credential-span
  "[start end] of what follows the first colon of the raw word s[from, to) (an
  escaped colon counts), or nil without a colon or a password; the quote that
  holds the colon stays closed."
  [^String s from to]
  (letfn [(bounds [c q]
            (let [start (inc c)
                  end (if (and q (> to start) (= (.charAt s (dec to)) q)) (dec to) to)]
              (when (< start end) [start end])))]
    (loop [i from q nil]
      (when (< i to)
        (let [ch (.charAt s i)]
          (cond
            (= ch \:) (bounds i q)

            (and (= ch \\) (not= q \'))
            (if (and (< (inc i) to) (= (.charAt s (inc i)) \:))
              (bounds (inc i) q)
              (recur (+ i 2) q))

            (and (nil? q) (or (= ch \') (= ch \"))) (recur (inc i) ch)
            (= ch q) (recur (inc i) nil)
            :else (recur (inc i) q)))))))

(defn- add! [^ArrayList acc start end kind]
  (when (< start end) (.add acc [start end kind])))

(defn- scan-curl-args!
  "Records the -u/--user credentials of the curl arguments s[from, to) and
  returns where the command ends: at an unquoted ; | or &, at a newline (a
  backslash-newline continues it), at a prose word that ends a sentence (\"curl is a CLI.\"), or at to. -u and --user as the next
  word, --user=, a clustered short flag (-su) and the credential attached
  (-uadmin:pw) are recognized after the quotes and backslashes are resolved."
  [^String s from to ^ArrayList acc]
  (let [boring (.matcher ^Pattern boring-re s)
        words (.matcher ^Pattern word-re s)]
    (loop [pos from pending? false]
      (let [pos (if pending?
                  pos
                  (do (.region boring pos to) (.lookingAt boring) (.end boring)))]
        (if (or (>= pos to) (not (do (.region words pos to) (.lookingAt words))))
          to
          (let [e (.end words)]
            (cond
              (>= (.start words "ws") 0) (recur e pending?)
              (or (>= (.start words "nl") 0) (>= (.start words "sep") 0)) pos
              :else
              (let [w (subs s pos e)
                    unq (unquote-word w)
                    [_ head attached] (or (re-matches #"(?s)(--user=)(.*)" unq)
                                          (re-matches #"(?s)(-[A-Za-z0-9]*?u)(.+)" unq))]
                (cond
                  (str/blank? unq) (recur e pending?)

                  pending?
                  (do (when-let [[a b] (credential-span s pos e)] (add! acc a b "curl"))
                      (recur e false))

                  head
                  (do (when attached
                        (when-let [[a b] (credential-span s pos e)] (add! acc a b "curl")))
                      (recur e false))

                  (re-matches #"--user|-[A-Za-z0-9]*?u" unq) (recur e true)
                  (re-matches #"[A-Za-z0-9]+[.!?]" w) pos
                  :else (recur e false))))))))))

(declare scan!)

(defn- token-kind [^Matcher m]
  (some #(when (>= (.start m ^String %) 0) %) token-kinds))

(defn- jwt-span
  "[start end] of the JWT in the dotted runs the zero-width jwt match m stands
  at: from the first eyJ at the start of the first run or after a -, to the end
  of the third run; nil when no eyJ in the first run has 10 characters after it."
  [^String s ^Matcher m]
  (let [p (.start m "jwt")
        e1 (.end m "jrun")
        e3 (.end m "jtail")
        run (subs s p e1)]
    (loop [i (.indexOf run "eyJ")]
      (when (and (>= i 0) (<= (+ i 13) (count run)))
        (if (or (zero? i) (= (.charAt run (dec i)) \-))
          [(+ p i) e3]
          (recur (.indexOf run "eyJ" (int (inc i)))))))))

(def ^:dynamic *tokens*
  "start -> [end kind] of the provider tokens and JWTs found (and masked) first."
  {})

(defn- exact-kind
  "The token kind when s[from, to) is exactly one provider token or JWT."
  [from to]
  (let [[end kind] (get *tokens* from)]
    (when (= end to) kind)))

(defn- name-char? [c]
  (or (and (< (int c) 128) (Character/isLetterOrDigit (char c))) (= c \_) (= c \.) (= c \-)))

(defn- resume-point
  "Where scanning goes on after the unquoted value s[b0, b1) was hidden. The
  value is a run that ends at whitespace, a quote, , or ;, so a structure that
  starts inside it can run on past its end: a name that ends it (\"abc
  PASSWORD: x\" has the value of PASSWORD after the space), or a command after
  a | & or $( in it (\"x|curl -u a:b\"). Scanning goes on from the earliest of
  those starts, else from b1: never from every inside position, which would
  rescan the value for each assignment in it."
  [^String s b0 b1]
  (let [n (- b1 b0)
        v (subs s b0 b1)
        cmd (max (.lastIndexOf v "|") (.lastIndexOf v "&") (.lastIndexOf v "$("))
        end (if (and (pos? n) (#{\= \:} (.charAt v (dec n)))) (dec n) n)
        ;; the whole run, however long: the next token cannot start inside it
        name-start (loop [i end]
                     (if (and (pos? i) (name-char? (.charAt v (dec i)))) (recur (dec i)) i))]
    (+ b0 (min (if (neg? cmd) n cmd) (if (= name-start n) n name-start)))))

(defn- assignment!
  "Records the value of the assignment whose name and separator m matched, and
  returns where scanning goes on: after the value, or at the name that ends it."
  [^String s ^Matcher m ^ArrayList acc]
  (let [n (count s)
        ;; the match stops at the end of a sub-scan's region: its value may
        ;; follow the whitespace beyond
        vs (loop [i (.end m)] (if (and (< i n) (Character/isWhitespace (.charAt s i))) (recur (inc i)) i))
        vm (doto (.matcher ^Pattern value-re s)
               (.useTransparentBounds true)
               (.useAnchoringBounds false)
               (.region (int vs) (int n)))]
    (if-not (.lookingAt vm)
        vs
        (let [group (cond (>= (.start vm "qbody") 0) "qbody"
                          (>= (.start vm "ebody") 0) "ebody"
                          :else "ubody")
              unquoted? (= group "ubody")
              b0 (.start vm ^String group)
              b1 (.end vm ^String group)
              n (- b1 b0)
              value (when (or (< n 40) (< n 6) unquoted?) (subs s b0 b1))]
          ;; max_tokens: 4000 names a token but is not one (a quoted number is
          ;; exempt only below the 6 characters of an unquoted value), and a
          ;; value an earlier redaction replaced stays
          (when-not (or (and unquoted? (< n 6))
                        (and value (or unquoted? (< n 6)) (re-matches #"\d+" value))
                        (and value (< n 40) (re-matches marker-re value)))
            (add! acc b0 b1 (or (exact-kind b0 b1) "assignment")))
          (if unquoted? (resume-point s b0 b1) b1)))))

(defn- step!
  "Decides the token the matcher m found and returns where scanning goes on."
  [^String s ^Matcher m to ^ArrayList acc mode]
  (let [found? (fn [^String g] (>= (.start m g) 0))
        start (.start m)]
    (cond
      (= mode :tokens)
      (if-let [kind (token-kind m)]
        (let [end (.end m)
              i (when-not (= kind "anthropic")
                  (.indexOf (subs s start (min to (+ end 6))) "sk-ant-"))
              nm (when (and i (pos? i) (< i (- end start)))
                   (doto (.matcher ^Pattern anthropic-re s) (.region (int (+ start i)) (int to))))]
          (add! acc start end kind)
          ;; an Anthropic key can start inside another token's characters
          (when (and nm (.lookingAt nm)) (add! acc (.start nm) (.end nm) "anthropic"))
          end)
        (do (when-let [[a b] (jwt-span s m)] (add! acc a b "jwt"))
            (inc start)))

      (found? "curl")
      (if (= mode :args)
        (inc start)
        (let [ce (.end m)]
          (scan! s start (- ce 4) acc :args)
          (let [end (scan-curl-args! s ce to acc)]
            (scan! s ce end acc :args)
            end)))

      (found? "asg") (max (.end m) (assignment! s m acc))

      (found? "url")
      ;; scanning goes on inside it: the scheme and the password can hold a token
      ;; or an assignment of their own
      (do (add! acc (.start m "upw") (.end m "upw") "url")
          (inc start))

      (found? "bearer")
      (let [vm (doto (.matcher ^Pattern bearer-value s) (.region (int (.end m)) (int (count s))))]
        (when (.lookingAt vm) (add! acc (.start vm) (.end vm) "bearer"))
        (.end m))

      (found? "basic")
      (let [vm (doto (.matcher ^Pattern basic-value s) (.region (int (.end m)) (int (count s))))]
        (when (and (.lookingAt vm) (basic-credential? (.group vm)))
          (add! acc (.start vm) (.end vm) "basic"))
        (.end m))

      :else (inc start))))

(defn- scan!
  "Records the spans to hide in s[from, to). mode :all is the whole text; :args
  is the arguments of a curl command (a nested curl is a word there); :tokens
  is a name, for the provider tokens and JWTs in it."
  [^String s from to ^ArrayList acc mode]
  ;; fewer than 8 characters hide nothing (the shortest is a name, a separator
  ;; and a 6-character value)
  (when (<= 8 (- to from))
    (let [m (doto (.matcher ^Pattern (if (= mode :tokens) tokens-re master-re) s)
              (.useTransparentBounds true)
              (.useAnchoringBounds false))]
      (loop [pos from]
        (when (<= 8 (- to pos))
          (.region m (int pos) (int to))
          (when (.find m)
            (recur (long (step! s m to acc mode)))))))))

(defn- apply-spans
  "s with the spans replaced by their markers. Overlapping spans merge into one
  that keeps the kind of the first; spans that only touch stay separate."
  [^String s ^ArrayList acc]
  (if (.isEmpty acc)
    s
    (let [sb (StringBuilder.)
          flush (fn [pos [a b kind]]
                  (.append sb s (int pos) (int a))
                  (.append sb "[redacted:")
                  (.append sb ^String kind)
                  (.append sb "]")
                  b)]
      (loop [spans (sort-by first (vec acc))
             pos 0
             [cs ce ck] nil]
        (if-let [[a b kind] (first spans)]
          (cond
            (nil? cs) (recur (rest spans) pos [a b kind])
            (< a ce) (recur (rest spans) pos [cs (max ce b) ck])
            :else (recur (rest spans) (flush pos [cs ce ck]) [a b kind]))
          (let [pos (if cs (flush pos [cs ce ck]) pos)]
            (.append sb s (int pos) (count s))
            (str sb)))))))

(def ^:private anchors
  ;; Every token contains one of these (lowercased), so text without them is
  ;; returned unscanned: most of the indexing time was redaction.
  ["secret" "token" "passw" "key" "sk-" "sk_" "rk_" "ghp_" "gho_" "ghu_" "ghs_" "ghr_"
   "github_pat_" "akia" "asia" "xox" "aiza" "glpat-" "npm_" "eyj" "bearer" "://"
   "authorization" "curl" "-----begin"])

(defn- private-key-blocks
  "The [start end] of each private key block, from its BEGIN line to its END
  line or the end of the text, in order. Blocks are found first and the text
  between them scanned after, so nothing in a block is read as anything else."
  [^String s]
  (let [bm (.matcher ^Pattern private-key-begin s)
        em (.matcher ^Pattern private-key-end s)
        n (count s)]
    (loop [pos 0 blocks []]
      (.region bm (int pos) (int n))
      (if-not (.find bm)
        blocks
        (let [end (do (.region em (int (.end bm)) (int n))
                      (if (.find em) (.end em) n))]
          (recur end (conj blocks [(.start bm) end])))))))

(defn- mask
  "s with each [start end] range of spans replaced by a run of ]."
  [^String s spans]
  (if (empty? spans)
    s
    (let [sb (StringBuilder. s)]
      (doseq [[a b] spans]
        (.replace sb (int a) (int b) (String. (char-array (- b a) \]))))
      (str sb))))

(defn redact
  "s with every secret replaced by [redacted:<kind>]; nil stays nil."
  [s]
  (when s
    (let [lower (str/lower-case s)]
      (if-not (some #(str/includes? lower %) anchors)
        s
        (let [acc (ArrayList.)
              blocks (if (str/includes? lower "-----begin") (private-key-blocks s) [])
              text (mask s blocks)
              found (ArrayList.)
              _ (scan! text 0 (count text) found :tokens)
              ;; a token that starts or ends a name (npm_<token>_API_KEY=value) stays
              ;; in the text, for its assignment to be read
              sepm (.matcher ^Pattern name-end-re text)
              text (mask text (remove (fn [[_ b]]
                                        (.region sepm (int b) (int (min (count text) (+ b 256))))
                                        (.lookingAt sepm))
                                      found))
              tokens (into {} (map (fn [[a b kind]] [a [b kind]])) found)]
          (binding [*tokens* tokens]
            (scan! text 0 (count text) acc :all))
          (doseq [[a b] blocks] (add! acc a b "private_key"))
          (doseq [[a b kind] found] (add! acc a b kind))
          (apply-spans s acc))))))
