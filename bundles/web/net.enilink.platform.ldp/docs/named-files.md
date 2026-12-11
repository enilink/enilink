# Named files: `/files/{name}?model=M`

Status: **implemented** in `NamedFiles` and `FilesLdpService`. It builds on the file attachments of PR #40.

## Motivation

Today a file in `/files` is addressed by its content: `/files/sha256-…?model=M`. That URL is
immutable, which is good for caching, but it changes whenever the content changes. Clients
that want to link to "the current version of `restart.txt` in model M" have to keep track of
keys themselves.

Named files add a second kind of URL that identifies a file *within a model* and whose content
may change:

```
PUT    /files/restart.txt?model=M     store the body and point the name at it
GET    /files/restart.txt?model=M     the current content
DELETE /files/restart.txt?model=M     remove the name
```

Key URLs stay as they are. Each named file always points to an attachment, so the key URL of
its current content keeps working as an immutable version.

## URLs

A named file is addressed by **one path segment** after `/files/`, which is the
percent-encoded UTF-8 name. The `model` parameter is required, as for all other requests
except OPTIONS. Names are unique per model, not globally.

**How a segment is read:**

1. A segment that is a valid key (`FileStore.isValidKey`, e.g. `sha256-<64 hex>` or
   `sha1-<40 hex>`) is a **key**, with today's behaviour (PUT verifies the body against the key).
2. Every other segment is a **name**.

`index` stays reserved, because Lift maps `/files/` to `/files/index`.

Names are decoded from the raw request URI, because Lift decodes `+` as a space (as in forms) and
drops the suffix (`.txt`) from its parsed path.

**Valid names:**

- They are decoded from percent-encoding and normalized to Unicode NFC, so a composed and a
  decomposed `ü` are the same name.
- They are case-sensitive.
- They are 1 to 255 characters long, contain no `/`, `\` or control characters, and are not
  `.`, `..` or `index`. An encoded `%2F` is rejected too.
- They must not be valid keys. Such names can't be addressed, so PUT rejects them with `400`.

Subfolders (`/files/docs/restart.txt`) are not part of this proposal, see the open questions.

## Data in the model

A named file is a resource in the model that points to an attachment, like the binary
resources of LDP containers do:

```turtle
<{M}#files/restart.txt> a ldp:NonRDFSource ;
    dcterms:title "restart.txt" ; dcterms:format "text/plain" ;
    dcterms:identifier <blobs:sha256-…> ;      # the current content
    dcterms:created "…"^^xsd:dateTime ;
    dcterms:modified "…"^^xsd:dateTime ;
    dcterms:creator <user> .

<blobs:sha256-…> a ldp:NonRDFSource ;           # the attachment record from PR #40
    dcterms:format "text/plain" ; dcterms:title "restart.txt" ; dcterms:extent 1234 ;
    files:attachmentProof "hmac-sha256:…" .
```

**IRI of a named file:** `{M}#files/{percent-encoded name}`. If the model IRI already has a
fragment, e.g. `http://example.org/onto#`, the fragment is dropped first, giving
`http://example.org/onto#files/restart.txt`. Since names contain no `/`, `files/` is the only `/`
in the fragment.

- **Unique by construction:** since the IRI is derived from the name, two PUTs of the same name
  write the same resource. Looking names up by a property such as `files:name` would need a
  uniqueness check on every write, and statements written by other means (e.g. SPARQL) could
  still create duplicates.
- **Outside the URI spaces the model already uses:** models often have path-like resources below
  their IRI (`{M}/items/1`), and configured LDP containers map request paths to resources of the
  model whose IRI is a prefix of the path. Request paths never contain fragments, so named files
  can't be reached through an LDP container or collide with members created there. The fragments
  of a model are usually terms like `#Person`, which don't contain a `/`.
- **Dereferenceable:** clients don't send the fragment, so requesting the IRI fetches the model
  document `{M}`, which describes the named file and points to its content (the "hash IRI"
  pattern of Linked Data). The content itself is served at `/files/{name}?model=M`.
- **Short in Turtle:** with `@base <{M}>`, the IRI is just `<#files/restart.txt>`.
- **Works with the generic LDP view:** `GenericLdpService` takes resource IRIs as query parameters
  and supports fragments, e.g. `/ldp/?model=M&resource=…%23files%2Frestart.txt`.

**Format and title:** the named resource has its own `dcterms:format` and `dcterms:title` (the
name), which are used for `Content-Type` and `Content-Disposition`. The attachment record keeps the
metadata it was first attached with, since identical content may be shared by several names and
key URLs.

**WriteRestricted models:** users may only change resources they have an ACL for. A new named
file is therefore written as the system user, with `<file> acl:owner <user>`, so that its creator
can replace and delete it later on. Records of content that nothing refers to anymore are removed
as the system user, too, since they may belong to others.

**Security:** anyone who can write M may change the named resource by other means, e.g. point
`dcterms:identifier` at another key with SPARQL. This is safe, because a named file is only
served if its content has a valid attachment proof in M (the same check as for LDP binary
resources in PR #40). A pointer to content that isn't attached to M is answered like a missing
name (`404`).

## Operations

| Request | Needs on M | Effect |
|---|---|---|
| `OPTIONS /files/{name}` | – | `Allow: OPTIONS, HEAD, GET, PUT, DELETE` |
| `GET`/`HEAD /files/{name}?model=M` | read | Serves the current content, see below. `404` if the name doesn't exist or its content isn't attached |
| `PUT /files/{name}?model=M` | write | Stores the body, attaches it to M and points the name at it. `201` if the name was created, `200` if it was replaced |
| `DELETE /files/{name}?model=M` | write | Removes the named resource. Its content is detached if nothing else in M refers to it. `204`, or `404` if the name doesn't exist |
| `POST /files/{name}` | – | `405` |
| `POST /files?model=M` | write | Unchanged: stores the content and returns key URLs. `Slug` only sets the title |

### GET and HEAD

Like key URLs, with these differences:

- **`ETag`:** the key of the current content (`"sha256-…"`), so it changes with the content and
  `If-None-Match` works as before.
- **`Content-Location`:** the key URL of the current content (`/files/sha256-…?model=M`), which
  is an immutable version of the file.
- **`Content-Disposition`:** uses the name. `?name=` and `?download` work as for key URLs.
- **`Cache-Control: private, no-cache`**, ranges, `Link: rel="up"` and the security headers stay
  the same.

### PUT

- **Body:** a raw body, as for key URLs. Multipart and form bodies get `415`. `Content-Type`
  becomes the format of the named file, and of the attachment if the content is new to M.
- **Integrity check:** an optional `Content-Digest: sha-256=:…:` header lets the server verify the
  body (`422` on mismatch), as for POST today.
- **`Slug`:** ignored, since the name comes from the URL.
- **Lost updates:** `If-Match: "sha256-…"` replaces the content only if the name still points to
  that key (`412` otherwise). `If-None-Match: *` creates the name only if it doesn't exist yet,
  even if its content isn't attached (`412` otherwise). Without these headers, the last PUT wins.
- **Previous content:** it is detached if nothing else in M refers to it, in the same transaction
  that points the name at the new content.
- **Response:** `Location` (only for `201`), `ETag` and `Content-Location` of the new content.

### DELETE

- **What is removed:** the named resource. Its content is detached if nothing else in M refers
  to it. The content stays in the file store.
- **Conditional delete:** `If-Match` is supported as for PUT.

### Container listing

`GET /files?model=M` lists named files and attachments:

```turtle
</files?model=M> ldp:contains </files/restart.txt?model=M>, </files/sha256-…?model=M> .
</files/restart.txt?model=M> foaf:primaryTopic <{M}#files/restart.txt> .
<{M}#files/restart.txt> dcterms:identifier <blobs:sha256-…> ; dcterms:title "restart.txt" .
```

Clients can tell which key a name currently points to. See the open questions about hiding
attachments that are only reachable through a name.

## Status codes

| Code | When |
|---|---|
| `400` | Missing `model`, invalid name (e.g. contains `/`, is a valid key, is `index`) |
| `401`, `403`, `404` | As for key URLs: anonymous users, readable models that can't be changed, unreadable or missing models, missing names |
| `405` | POST on a name |
| `412` | `If-Match` or `If-None-Match` doesn't hold |
| `413` | Body larger than `net.enilink.filestore.maxSize` |
| `415` | Multipart or form body |
| `422` | `Content-Digest` doesn't match the body |

## Behaviour changes

- **Segments that aren't keys:** `PUT /files/not-a-key?model=M` currently answers `400 Invalid key`.
  With named files it creates the name `not-a-key`, so the test `putRejectsInvalidKeys` changes
  accordingly. `GET` on such a segment currently answers `404` and keeps doing so if the name
  doesn't exist.
- **Container listing:** it gains entries for named files.

## Implementation sketch

- **`NamedFiles`** (new, next to `Attachments`): parses and validates names, maps a name to its
  fragment IRI (dropping a fragment of the model IRI), looks up the current key (only if attached), and sets or removes a name within a transaction.
- **`FilesLdpService`:** `FilePath` distinguishes keys from names, and new handlers serve GET,
  PUT and DELETE for names. Downloads reuse `FileService.serveFile` with extra headers
  (`Content-Location`).
- **`FileService`:** a variant of `storeUploads` for a single raw body that is stored without an
  expected key, since `putBody` needs one.
- **Detaching:** `Attachments.detachUnreferenced` is used for DELETE and for the previous content
  on PUT.

## Tests

- PUT creates a name (`201`), PUT again replaces it (`200`). GET serves the new content with
  `ETag` and `Content-Location` of the new key, and the old key URL still serves the old content
  as long as something refers to it.
- The previous content is detached when nothing else refers to it, and kept when something does.
- `If-Match` and `If-None-Match: *` (`412`), `Content-Digest` mismatch (`422`).
- DELETE (`204`, then `404`), with content detached unless referred to otherwise.
- Names with spaces and non-ASCII characters round-trip, and NFC and NFD forms address the same name.
- IRIs: `{M}#files/{name}` for models without a fragment, and the fragment of the model IRI is
  dropped for models like `http://example.org/onto#`.
- Invalid names: `/`, `%2F`, `..`, `index`, and names that are valid keys (`400`).
- A named resource written with SPARQL that points to content not attached to M gets `404`.
- ACLs in a model set with ACLs: readers GET, only writers PUT and DELETE, others get `404`,
  anonymous users get `401`.
- The listing contains named files with their current key.

## Alternatives considered

- **Path IRI `{M}/files/{name}`:** could collide with resources that the model already has below
  its IRI. If the model is also an LDP container, named files would become reachable through the
  container at `/{container}/files/{name}` and could collide with members created there. Requesting
  the IRI would only lead somewhere if the server served that path.
- **URN `urn:enilink:file:…`:** no collisions, but it can't be dereferenced, and it would have to
  contain the model IRI to be unique per model.
- **Any IRI with a `files:name` property:** gives free choice of IRIs, but names would need a
  uniqueness check on every write, and statements written by other means could still create
  duplicates.

## Open questions

1. **Subfolders:** should `/` be allowed in names (`/files/docs/restart.txt`)? That would raise
   the question of folder listings and of whether folders are LDP containers.
2. **Listing:** should attachments that are only reachable through a name be hidden from the
   listing to avoid duplicates?
3. **Renaming:** is PUT of the new name plus DELETE of the old one enough, or is a dedicated
   operation needed (e.g. `MOVE` or a PATCH of the title)?
4. **History:** should replaced content stay reachable through the name, e.g. with
   `prov:wasRevisionOf` links between versions, instead of being detached?
5. **LDP containers:** should binary resources of LDP containers and named files share their
   implementation, since both are resources that point to attachments?
