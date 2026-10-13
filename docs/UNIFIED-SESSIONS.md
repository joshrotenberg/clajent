# Managed-session contract work

The first slice is internal and pure: `clajent.internal.session-request/plan`.
Existing public one-shot `clajent.core/plan`, `start!`, `run!`, `snapshot` and host
`cancel!` retain their current contracts. No common session opener is implemented yet.

```clojure
(require '[clajent.internal.session-request :as session])
(session/plan {:provider :codex
               :cwd "/tmp"
               :provider-options {:ephemeral false
                                  :config {"future_extension" [false nil "literal"]}}})
```

The closed ordinary-map envelope requires `:provider` (`:claude` or `:codex`) and an
absolute, nonblank, NUL-free `:cwd` string. Optional `:provider-options` must be an
ordinary map; absent and empty remain distinct in the retained request. Explicit nil,
records, wrong provider types and unknown opening fields reject without coercion.
Cwd is lexical host-path validation only: it is not resolved, normalized, checked for
existence, created or read. Real launch still requires an existing directory.

Provider options have an explicit stage boundary:

| Provider | Transport | Option authority/stage | Planned process |
| --- | --- | --- | --- |
| Claude | `:claude-duplex` | Existing `claude-duplex/argv`, spawn-time typed options | `claude` plus pinned stream-json args |
| Codex | `:codex-app-server` | Existing `codex-thread/params`, typed thread/start options | `codex app-server --listen stdio://` |

Common cwd is explicitly mapped to process cwd and Codex thread/start cwd. Native
`:binary`, `:cwd` and `:argv` overrides inside provider options reject as owned fields.
The current slice uses provider-named binaries when :binary is absent. Executing
initialization/thread creation, filesystem admission and resource handles are later contracts. It
injects no model/approval/persistence/effort/capability settings. Thread option false
values and designated string-keyed JSON config extension data retain native types and
presence. Claude launch options keep their existing typed/conflict validation. Unsupported
turn-only fields do not become opening options just because another transport accepts them.

The returned plan contains `:status :planned`, the exact original `:request`, provider/
transport, a process description and `:native-options` with `:stage :launch` or
`:thread-start`. It contains no observed session, connection ID or initialized/ready
fact. This pins a local implementation path, not a runtime capability negotiation or
native setting-adoption proof. Explicit native interrupt and host termination remain
separate operations; Claude steering/queues are not invented by this envelope.

Codex accepts an optional explicit initialization intent:

```clojure
{:provider :codex :cwd "/tmp"
 :initialization {:params {"clientInfo" {"name" "clajent" "version" "0.0"}
                           "capabilities" {"experimentalApi" false}}
                  :timeout-ms 2000}}
```

`:initialization` is a closed ordinary map requiring ordinary-map `:params` and
`:timeout-ms` (an integer from 1 through Integer/MAX_VALUE). Absence keeps the earlier
plan unchanged and inserts no initializer or wait. Explicit nil rejects. Claude rejects
this Codex-only container. A successful plan retains exact params/wait under
`:initialization` with `:stage :initialize`; it neither executes a handshake nor reports
capabilities/ready state. No capability is automatically enabled.

`codex-initialize/validate!` is the single pure native input authority, also called by
`codex-connection/initialize!` before phase mutation/RPC/write. It preserves the existing
direct-native domains/errors: clientInfo name/version strings (including empty/NUL),
capabilities omitted/null/map, experimentalApi omitted or exact boolean, and unknown
native extension fields. Explicit nil experimentalApi remains invalid. Direct-native
map records remain accepted; the common outer params container requires an ordinary map.
Native extension data remains opaque: this input check does not prove JSON encodability,
server schema compatibility or capability negotiation. Serialization/server validation
still apply when a caller executes the native transport. Requested capability values do
not become negotiated facts during planning.

Optional top-level `:binary` selects one exact nonblank NUL-free command string. It
is preserved as the process executable, without lookup, path normalization, shell
splitting, home expansion or reading an executable. Relative/absolute command names,
spaces and literal punctuation are permitted; a string containing command-like words
is still one executable name. Omission uses the provider name. Explicit nil/false,
blank strings and NUL reject. Provider-options binary/argv/cwd overrides remain owned,
and selecting a binary never changes the pinned protocol arguments or native options.

Optional `:thread-timeout-ms` is Codex-only and uses the same bounded integer domain
as initialization waits. It appears beside thread-start params as `:native-options`
`:timeout-ms`, never inside the RPC params. It limits a future local wait on the projected
thread creation result, separately from `:initialization :timeout-ms`. Existing native
thread/start still returns distinct write/reply/result promises and has no added wait or
retry. A timeout is not evidence of remote cancellation or absence of thread effects.

`open-plan` checks complete setup intent for a future opener: Codex requires both explicit
initialization and a thread wait. It returns the same planned description, without a
ready/executable-availability fact. `plan` keeps partial inspection compatible when
setup fields are absent. Claude needs no Codex setup intent and rejects supplied Codex
waits/initialization. Filesystem admission, encoding/server acceptance, bounded cleanup
and process ownership still belong to execution; this check performs none of them.

```clojure
(session/open-plan
 {:provider :codex :cwd "/tmp" :binary "./codex-wrapper"
  :initialization {:params {"clientInfo" {"name" "clajent" "version" "0.0"}}
                   :timeout-ms 2000}
  :thread-timeout-ms 3000})
```

Error data contains bounded indexed paths/reasons, with native paths prefixed by
`:provider-options` and opaque/oversized native keys replaced by `:unknown-key`. It
omits original values, bulk unknown-key lists and native exception payloads. Original
request/config remains in a successful plan for caller inspection, not diagnostic output.

`envelope-schema` is optional Malli shape data derived from the envelope descriptors and
shared predicates. Core has no Malli runtime dependency. The optional pilot proves shape/
explainer parity; it does not duplicate native option validation or export a portable
JSON Schema for arbitrary predicates. Native semantic/state/identity validation remains
in existing authorities. Spec-compatible nil-pass work checkers remain unchanged.

Source reference: clean Due commit `76d33d410319d860425a2dd3609863a4ba5ca565`,
`src/request.rs`, `src/contracts.rs`, `schemas/run-request.schema.json`. Useful design
boundaries are a closed request shape, omission/null distinctions, shape validation
separate from merged semantic validation, and offline contract inspection. Due's partial
profile/CLI overlays, nullable defaults, relative cwd, effort enum and native-args surface
are not copied into this managed-session contract. This was read-only source inspection;
no Due execution, worker review, A/B trial or runtime interoperability is claimed.
