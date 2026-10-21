# Independent findings reproduced, without replacing earlier attempts

Both runtimes ran22tests/109assertions with nine failures/zero errors. Exact
child lookup falsely reported absence/uniqueness, explicit unsupported file roots
looked empty, same-provider overlapping roots were accepted, expanded Unicode
lowercase indices misplaced snippets, and changing native parent IDs were hidden.

Caller repaired exact lookup independently of list/search visibility, validates
same-provider root overlap passively, diagnoses unsupported explicit file roots,
keeps first parent with conflict diagnostics, and maps folded search offsets back
to original source coordinates. Short snippets now reserve space for the first
term too. Added an explicit Codex-child exact lookup check after this reproduction.
