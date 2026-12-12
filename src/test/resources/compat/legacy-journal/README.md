These synthetic journal records were written using
`42.22.2/src/zombie/savefile/ApocBRPersistenceJournal.java` from commit
`3aceec8`. The current test suite materializes the original checkpoint and
log bytes and reads them with the Maven agent's journal.

The account sample changes the role of `fixture-user`. The unknown sample
contains an unsupported operation and checks that opening it leaves the
journal untouched. The two sale samples contain an NPC sale with a bundled
item and an older sale whose serialized record has no bundle field.
