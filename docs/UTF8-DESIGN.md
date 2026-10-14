# Strict UTF-8 input design

Status: helper and bounded frame/artifact wiring implemented October14,2026; managed gates remain.
Malformed-byte admission deliberately narrows; public exports/arities/support tiers are unchanged.
Prior replacement behavior remains in the [dated audit](EXECUTION-REFERENCE.md#utf-8-decoding-audit).
This design chooses a local encoding error mapping; it does not claim a native provider failure.

## Boundary and compatibility

Decode one already bounded byte array using a fresh UTF-8 CharsetDecoder with both malformed
and unmappable input actions set to REPORT. Return its entire string without trimming, Unicode
normalization, BOM removal or newline conversion. Valid literal U+FFFD, NUL and supplementary
characters remain valid input; JSON syntax/envelope checks remain a separate subsequent stage.
Do not search decoded strings for replacement characters to infer encoding validity.

The wiring deliberately narrows admission: malformed bytes that currently produce replaced
text would fail locally. All valid UTF-8 remains exact decoded text, not retained original wire
bytes. No retry, provider option or automatic fallback to replacement decoding is proposed.
Supported runner hardening would preserve exports/arities and native payload authority, but this
change must be called out in pre-release compatibility notes rather than described as identical
behavior. Stderr diagnostic decoding and outbound string encoding are outside this slice.

Existing raw-byte checks run first. Stdout framing excludes CR/LF delimiters and checks the first
excess payload byte; answer-file reading counts every byte through EOF. Only a completed bounded
frame/document reaches decoding. If both oversized and malformed, existing output-limit errors
win. This does not bound parser memory, aggregate output, read-ahead, filesystem latency or time.

## Implemented helper and consumer mapping

The internal helper [utf8/decode](../src/clajent/internal/utf8.clj) accepts supplied bytes; it does no I/O or size-policy
selection. Each call creates its own decoder, so a failed call cannot poison later decoding.
Only CharacterCodingException becomes a constant exception message and bounded data:

```clojure
(ex-info "Invalid UTF-8 input" {:kind :transport :reason :invalid-utf8})
```

Do not retain input bytes, offsets, native IDs, path names, CharsetDecoder messages or a raw cause
in that local error. Unexpected exceptions retain the existing failure path. The helper does not
validate JSON, authenticate origin or establish native completion. :decode remains the existing
structured-content/JSON concern; :invalid-utf8 identifies the preceding byte conversion failure.

| Consumer | Current mapping | Authority retained |
| --- | --- | --- |
| One-shot stdout | Preserve only the known helper kind/reason through process/stream!, then add :stream :stdout. The catch retains only this exact helper data or the existing output-limit branch. | First failure/earlier stop policy, accepted session/partial evidence, original callback/native frames and direct-child cleanup. Invalid frame is never parsed or emitted. |
| Codex answer file | read-utf8! calls the helper after the cap and adds :artifact :last-message to this known local error; IOException wrapping remains separate. | Accepted native terminal/identity/partial output and owned artifact cleanup; invalid answer is never text/data/last-message success. |
| Owned stdio stdout | fail! preserves the known helper kind/reason and adds its actual transport. Other unknown exceptions retain generic stream failure behavior. | Atomic first close cause, closed admission, original pending writes/replies/root/control promises and original cleanup pipeline. No root status fabricated from decoder success. |
| Common managed projection | :invalid-utf8 is explicitly included in shared error-reasons; plain/Malli parity checks preserve bounded closed errors. Actual common managed root/control mapping fixtures remain pending. | Separate opening/turn/control/cleanup reports, original scoped identities/resources and native-versus-local outcome rules. |

Only the known local failure should pass through these boundaries. Do not broadly grant arbitrary
transport ex-data, exception messages or provider fields admission into shared errors. The mappings exist; the table
does not establish all managed effects or native cause merely from schema-valid data.

## Pure prototype evidence

A scratch prototype used ByteBuffer.wrap and the standard CharsetDecoder on both installed runtimes.
JVM and Babashka each passed2tests/121assertions, zero failures/errors, exit0. Its 14 valid cases
cover empty input, NUL/CR/LF, lambda/crab, literal U+FFFD, retained BOM and boundaries U+0080,
U+07FF, U+0800, U+D7FF, U+E000, U+FFFF, U+10000 and U+10FFFF. Its 17 invalid cases cover lone
continuations, truncated two/three/four-byte sequences, overlong forms, encoded high/low surrogates,
out-of-range values, illegal lead bytes and ASCII where a continuation is required.

Each invalid case checks exact constant data/message, absent raw cause, unchanged supplied bytes
and subsequent successful literal-U+FFFD decoding. Each valid case checks exact text and unchanged
bytes. Both current readers separately still replace A-80-B and reject 80-78 at limit1 with the
existing output-limit/limit1/observed2 before decoding. These supplied-byte tests establish neither
actual provider behavior nor owned stdio/root/control/cleanup consequences.

Prototype: /private/tmp/clajent-strict-utf8-prototype.clj (scratch, not shipped or a durable test gate).
SHA256: a3c896180973bcd0d0a6fd22922112415910143607eafda0f1d835616b5cb631.
Commands, from the assigned library worktree:

```sh
clojure -Srepro -M /private/tmp/clajent-strict-utf8-prototype.clj
bb /private/tmp/clajent-strict-utf8-prototype.clj
```

## Durable helper evidence

The implemented helper and [default regressions](../test/clajent/utf8_test.clj) preserve the
prototype's14 valid/17 invalid cases, exact error/no raw cause/input unchanged and valid decoding
after each failed call. A49,167-byte whole-array case retains BOM, repeated lambda/crab, NUL,
CR/LF and literal U+FFFD across the readers' usual8KiB buffer size. This helper selects no size
policy and performs no I/O; callers remain responsible for bounds before supplying bytes.
Three new tests/116assertions pass on JVM and Babashka; focused existing reader checks bring each
run to9tests/156assertions. Full default JVM/Babashka suites each pass680tests/15291assertions,
zero failures/errors. They do not establish helper use by any reader or managed settlement.
The default test runner includes the new namespace. Shared error descriptors are unchanged;
This was the helper-only checkpoint; subsequent consumer/descriptor evidence is recorded below.

## Reader wiring evidence

Current default suites pass686tests/15467assertions per runtime, optional plain/Malli parity each
11tests/1102assertions. Reader regressions first exposed52 expected replacement-admission failures;
focused current JVM/Babashka checks pass18tests/687assertions, including synthetic one-shot and
Codex owned pending-RPC closure. See [VALIDATION.md](VALIDATION.md) for exact scope/remaining gates.
No paid provider/CLI or managed common root/control completion is established by this slice.

## Managed synthetic evidence

Three default tests use both real synthetic child transports for opening, active root and control
UTF-8 failures. Codex failures during initialize and thread-start return their exact failed stage,
no handle and stopped-child cleanup with the encoding close cause. Claude has no opening handshake:
its two explicitly ordered fixture cases cover failure before common opening-facts inspection
and after returning a locally ready handle. The former retains primary setup/connection-closed
and separate encoding cleanup cause; the latter keeps observed identity unknown after failure.
A test-only native opener wrapper orders the first case; this is not a new production wait.

Root fixtures wait until original start signals/accepted partial exist, then release malformed bytes
followed by a matching terminal in the same synthetic output write. Original root promises settle
closed, not completed/interrupted; partial and historical identity remain exact, answer/terminal
are absent, input count stays one. Cleanup stops the direct child and later close attempts cannot
replace the first error/frozen connection snapshot. These are controlled ordering checks, not an
exhaustive race proof or full process-tree containment guarantee.

Control fixtures cover both an unacknowledged request and an already acknowledged receipt. Bad
bytes close original pending reply/receipt/root promises in the former. In the latter the original
reply and acknowledged receipt stay unchanged while only the root closes locally. Written/receipt/
root promises remain distinct original objects, no receipt implies terminal interruption or success,
no retry/input resubmission occurs, and each case has exactly one start/one control. Tests inspect
native originals and public common projections separately; copied shape-valid data is not I/O proof.

This establishes the named synthetic orderings on JVM/Babashka, not real CLI/model encoding behavior,
arbitrary setup callback behavior, every pre-ack state or native interrupt causality. Earlier native
trial evidence remains separately dated. No production source/schema/dependency/export/tier changed
for these fixtures. See [VALIDATION.md](VALIDATION.md) for actual run counts and fixture corrections.

## Next implementation gates

1. Helper and bounded frame/artifact wiring are implemented. Durable regressions cover malformed
   EOF/LF/CR/CRLF, exact valid strings/literal U+FFFD and raw-cap precedence; an actual disposable
   malformed artifact preserves bounded context without a raw cause.
2. Initial actual synthetic one-shot fixtures for both providers pass: earlier accepted identity/partial
   output retained, no invalid callback/frame/answer promotion, original stop/result and cleanup.
3. Initial both-provider managed opening/root/control fixture gate is verified as scoped above.
   Original resources/known first-cause orderings/direct-child cleanup have actual toy evidence;
   arbitrary races, every pre-ack state and native efficacy remain outside that proof. The reason
   domain has separate plain/Malli parity checks, which are shape rather than completion evidence.
4. Run relevant JVM/Babashka tests; broader checks follow changed behavior or unresolved failures.
   No paid probe is required for these local mapping fixtures. Do not claim native efficacy from them.
5. Pin a new exact source candidate before a future review. The prepared [review packet](REVIEW-HANDOFF.md)
   still names85ace09 and is not independent approval of this design or later code.

Independent review and [packaging acceptance](PACKAGING.md) remain pending. This design does not
adopt release metadata, authorize publication or change app/primary checkout ownership.
