# Suspected parser portability gap was not reproduced

Both BB/JVM passed12tests/84assertions, zero failures/errors, including odd maps,
duplicate map keys and invalid string escapes returning the same typed
:invalid-skill-edn boundary. The caller's suspected parser exception difference
was disproved for these cases; no speculative parser repair was applied. Existing
reader/default handling and raw local results remain. Before final source commit,
also pin deterministic printing against caller print settings and exercise the
updated seed-reference helper. Current guide/lesson pins and terminal history are
retained. This is a successful contract probe, not a product regression.
