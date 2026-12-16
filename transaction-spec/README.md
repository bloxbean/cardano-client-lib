## Transaction Spec (cardano-client-transaction-spec)

Contains low level transaction serialization logic and utils to build transaction.

**Dependencies:** common, crypto, transaction-common, address, metadata

### Writing Dijkstra blocks (experimental)

`RawBlockBody` in `ledger-cbor` preserves the original transaction body, witnesses and auxiliary data.
Select the era explicitly. For a block without certificates, use
`RawBlockBody.of(Era.Dijkstra, transactions)`. For a certifying block, pass a
`RawLeiosCertificate` to `RawBlockBody.dijkstra(transactions, leios, null)`. The last argument accepts
a raw Peras payload where supported. The producer remains responsible for ledger validity, certificate
checks and the matching header fields.

The writer puts each validity flag last and treats a three-item submission as valid. When rebuilding an
existing block, use `block.transaction(i).bytes()` to retain any false flags. The submission returned by
`block.txBytes(i)` omits them.

Use `body.size()` and `body.hash()` for the header, then pass the signed header to `body.block(header)`.
Dijkstra commits to the complete encoded body with one Blake2b-256 hash. Shelley through Conway keep
their parallel arrays and their existing hash rules.
