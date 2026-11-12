(ns clajent.internal.redact
  "Secrets in transcript text replaced by [redacted:<kind>] before an agent
  reads them. The rules and their order are trovador's (src/redact.rs): the
  more specific shapes run first, so an Anthropic key is not reported as an
  OpenAI one."
  (:require [clojure.string :as str]))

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
   ["stripe" #"\b(?:sk_live_|rk_live_|sk_test_)[A-Za-z0-9]{16,}" 0 ["sk_live_" "rk_live_" "sk_test_"]]
   ["gitlab" #"\bglpat-[A-Za-z0-9_-]{16,}" 0 ["glpat-"]]
   ["npm" #"\bnpm_[A-Za-z0-9]{16,}" 0 ["npm_"]]
   ["jwt" #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}" 0 ["eyj"]]
   ["bearer" #"(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{16,})" 1 ["bearer"]]
   ;; userinfo cannot contain / ? or #, and the authority ends at the first of
   ;; them; the user may be empty, the password may contain @ (up to the last
   ;; @ before the host)
   ["url" #"(?i)(\b[a-z][a-z0-9+.-]*://[^\s/:@\"'`?#]*:)([^\s/?#\"'`]+)(?=@[^@\s/?#\"'`]*(?:[/?#\s\"'`]|\z))" 1 ["://"]]
   ;; the credential looks like padded base64, at least 8 characters, so
   ;; "Authorization: Basic authentication is used" is prose
   ["basic" #"(?i)(\bauthorization(?:\\?[\"'])?\s*:\s*(?:\\?[\"'])?basic\s+)((?:[A-Za-z0-9+/]{4}){2,}(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?)(?![A-Za-z0-9+/=])" 1 ["authorization"]]
   ;; only in a curl command (on the same line, not across a pipe or ;)
   ["curl" #"(?i)((?<![\w-])curl\b[^\n|;&]{0,500}?(?<!\S)(?:-u\s*|--user[=\s]\s*)[\"'`]?[^\s:\"'`]+:)([^\s\"'`]+)" 1 ["-u" "--user"]]
   ;; Quoted values: a sequence of (escaped character | any character but the
   ;; closing quote), on one line and at most 2000 characters, so an unclosed
   ;; quote redacts to the end of the line and costs no more than that. The name
   ;; may be quoted, and the quotes escaped, as in JSON tool arguments.
   ["assignment" #"(?i)(\b[A-Z0-9_.-]*(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)[A-Z0-9_.-]*(?:\\?[\"'])?\s*[=:]\s*)([\"'`])((?:\\.?|(?!\2)[^\\\n\r]){1,2000})" 2
    ["secret" "token" "passw" "key"]]
   ;; an escaped quote (JSON in JSON) closes at \" not preceded by a backslash
   ["assignment" #"(?i)(\b[A-Z0-9_.-]*(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)[A-Z0-9_.-]*(?:\\?[\"'])?\s*[=:]\s*)(\\[\"'`])((?:[^\\\n\r]|\\{2,}[\"'`]|(?!\2)\\){1,2000})" 2
    ["secret" "token" "passw" "key"]]
   ;; Separators inside one token belong to the value; trailing punctuation
   ;; and a sentence after whitespace do not.
   ["assignment" #"(?i)(\b[A-Z0-9_.-]*(?:SECRET|TOKEN|PASSWORD|PASSWD|API[_-]?KEY|ACCESS[_-]?KEY|PRIVATE[_-]?KEY)[A-Z0-9_.-]*(?:\\?[\"'])?\s*[=:]\s*)([^\s\"'`,;\\](?:[^\s\"'`,;\\]|[,;](?=[^\s\"'`,;\\])){5,})" 1
    ["secret" "token" "passw" "key"]]])

(defn redact
  "s with every secret replaced by [redacted:<kind>]; nil stays nil."
  [s]
  (when s
    (let [lower (str/lower-case s)]
      (reduce (fn [text [kind re keep anchors]]
                (if-not (some #(str/includes? lower %) anchors)
                  text
                  (str/replace text re
                               (fn [m]
                                 (let [m (if (string? m) [m] m)
                                       whole (first m)
                                       value (nth m (inc keep) whole)]
                                   ;; max_tokens: 4000 names a token but is not one, and a value an
                                   ;; earlier rule replaced keeps its more specific kind
                                   (if (and (= kind "assignment")
                                            (or (re-matches #"\d+" value) (re-matches #"\[redacted:[a-z_]+\]" value)))
                                     whole
                                     (str (apply str (take keep (rest m))) "[redacted:" kind "]")))))))
              s rules))))
