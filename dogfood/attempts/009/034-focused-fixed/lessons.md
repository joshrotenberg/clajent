# Fixed candidate passes focused checks with explicit runtime coverage

BB35tests/224assertions and JVM35/226 pass, zero failures/errors. Both runtimes
reject LF/CR/CRLF hidden5000-depth input before any EDN reader invocation and
accept valid comments. JVM additionally forces reader StackOverflowError to test
error translation; BB cannot construct that error reflectively. Both runtimes
cover repeated summary equality, scalar omission, class/message/journal bounds
and encoding loss. New full verification and actual updated owner-exit proofs
are still required, followed by independent review of the changed candidate.
