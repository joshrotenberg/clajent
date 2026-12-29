(ns clajent.internal.provider
  "The provider registry the one-turn path reads. An entry is what that path
  asks of one CLI, as data and functions:

  Request and plan (clajent.internal.request)
    :name                 the provider keyword
    :executable           the command to run, unless :binary names another
    :capabilities         {:structured-output :native or false, :resume,
                          :interrupt, :sandbox}; what the CLI can do. Without
                          native structured output, :output-schema is refused
    :option-keys          the :provider-options keys it accepts
    :validate-options     (fn [options request]); throws on invalid options
    :validate-session-id  optional (fn [id]); throws unless id can resume. A
                          provider without one takes any option value
    :native-schema-key    the schema key of its native options, for a
                          provider with a native namespace (clajent.claude,
                          clajent.codex)
    :argv                 (fn [{:keys [request provider-options schema]}])
    :artifacts            (fn [{:keys [request schema]}]): the files a launch
                          creates, [{:id :placeholder :content}]
    :artifact-flags       {artifact id, the flag its path follows in argv}
    :hermetic             its hermetic context rules (see
                          clajent.internal.hermetic/rules); without them a
                          hermetic :context is refused

  Run (clajent.internal.process)
    :after-turn           optional (fn [{:keys [plan child-env evidence
                          exit-code started-ms]}]): more context for the
                          result, read once the child has exited

  Events and result (clajent.internal.evidence)
    :retained-types       native event types :retain-events keeps
    :observe              (fn [evidence native]): evidence with one event
    :event                (fn [envelope native]): the common event
    :usage-key            the terminal event key that holds its token
                          counts; usage when absent
    :usage-keys           {native token count key, common key}
    :cost?                true when its terminal event reports a cost
    :with-context         optional (fn [evidence context])
    :terminal-error       (fn [evidence context]): the error its terminal
                          event means, or nil
    :session-error        optional (fn [evidence request])
    :exit-error           optional (fn [evidence base-error context]): a more
                          specific error for a process that failed without a
                          provider error for the turn (base-error is nil when
                          the turn itself finished), or nil
    :final-text           (fn [evidence context]): the turn's text, or nil
    :decode               optional (fn [text]): {:data} or {:error} for a
                          requested schema, when the answer arrives as text
    :cost                 optional (fn [terminal]): cost in USD
    :context-size         (fn [evidence context])
    :native               optional (fn [native evidence context]): its own
                          keys in the result's :native
    :data                 optional (fn [terminal]): {:data} when the terminal
                          event carries the structured answer
    :native-result        (fn [result]): its keys in a native call's
                          result, for a provider with a native namespace

  context is the map clajent.internal.evidence/project takes. Owned sessions
  (clajent.internal.session) do not read the registry yet."
  (:refer-clojure :exclude [get])
  (:require [clajent.internal.provider.claude :as claude]
            [clajent.internal.provider.codex :as codex]
            [clajent.internal.provider.gemini :as gemini]))

(def entries
  "Provider keyword to entry."
  {:claude claude/entry
   :codex codex/entry
   :gemini gemini/entry})

(defn names
  "The registered provider keywords, sorted."
  []
  (vec (sort (keys entries))))

(defn get
  "provider's entry, or nil when none is registered."
  [provider]
  (clojure.core/get entries provider))

(defn entry
  "provider's entry. Throws :kind :unsupported-configuration with the
  registered names in :providers when there is none; data is merged into the
  error."
  ([provider] (entry provider {}))
  ([provider data]
   (or (get provider)
       (throw (ex-info (str "Unsupported provider " (pr-str provider)
                            "; registered providers are " (pr-str (names)))
                       (merge {:kind :unsupported-configuration :provider provider
                               :providers (names)}
                              data))))))
