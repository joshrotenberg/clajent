# Independent review of the explicit skills runtime

Claude approved the supplied candidate, with four low findings and no high or
medium findings. Tools were disabled; the reviewer executed no checks. The caller
must still verify effects, accept the candidate and admit the current PR head.

This actual request consumed skills v1 through public read/select/render, with
3324 characters and the rendered hash retained in attempt.edn. The raw source,
canonical definition and rendered context are separate identities. The original
executed workflow recorded raw/rendered hashes; a separate caller guidance-binding
receipt pins its actual canonical selection without rewriting that workflow.
Future agent manifests now retain the canonical hash and selected operations too.

The remaining review lows are addressed by supplemental caller checks: exact/one
over node, aggregate character, collection and API-index bounds; archived Git v3
byte equality; explicit validation of current Git/skills seeds; and conservative
reader token behavior. Docs explicitly describe rejection of #, ^ and backslash
outside strings/comments, including inside tokens. No library source change is
needed; the full 011 verified protected tree remains the candidate.

The new supplemental checks run through the same saved process/task workflow.
These refinements do not pretend the reviewer ran them or consumed later helper
changes. The provider's completion/approval is distinct from caller acceptance
and remote integration. No recursive work, Due run or app restart occurred. The
bounded provider A/B remains deferred as recorded in 001; this is one independent
product review, with no model ranking claimed.
