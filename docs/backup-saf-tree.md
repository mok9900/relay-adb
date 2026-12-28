# SAF selected directory tree inventory and restore metadata foundation

**Explicit scope only.** After Android ACTION_OPEN_DOCUMENT_TREE returns a user-selected
content URI with a read grant and the user approves the data scope, invoke
SafTreeScanner(context).scan(uri, archivePrefix). This adapter does not create grants,
request broad storage permission, discover arbitrary roots or operate in the background.
The selected tree's root and every returned descendant are checked through
DocumentsContract. An unconfirmed descendant or provider error is skipped, never opened.

SafTreeScan exposes:
- files: relative portable entry path, declared size, MIME type, modified timestamp and
  on-demand open() stream. The selected tree gets an explicitly supplied unique
  files/... archive prefix. sources() maps to PortableBackup.Source.
- directories: path and observedEmpty (true = query returned no children, false = at least
  one row, null = failed/incomplete). Root and empty directories are included.
- skips: parent path and privacy-preserving reason. Hidden, credential-looking,
  private/Android/data/obb, unknown-size, unsupported virtual/partial and ambiguous
  paths excluded. MIME/extension checking is conservative and does **not** prove
  harmless contents; user consent and selection remain essential.
- completeForIncremental: false if any skip or traversal error, so a caller must never
  generate deletion tombstones based on such an index.
- manifestJson(): file/directory metadata, not provider IDs, URI grants or plaintext
  secrets. Store inside encrypted portable backup. A restoring engine can recreate
  empty dirs after authenticated package validation and user-selected destination;
  actual directory restoration and modification-time preservation are not yet implemented.

Each selected stream revalidates descendant relation and unchanged metadata before open.
The existing portable writer must read the exact declared length and verify EOF before
publication. No guarantee is made that a provider cannot change a file after inspection
or mix changes during reading. Discard incomplete packages rather than accepting a failed
file read as success. Long operations should be performed off the UI thread with
cancellation checks; blocking provider operations can still delay cancellation.

Pure tests use a fake provider graph (no real data). Device picker/grant, provider quirks
including providers that do not implement isChildDocument, cloud files, large real
datasets and actual directory restoration need disposable-device validation.
Sources: https://developer.android.com/reference/android/provider/DocumentsContract
and https://developer.android.com/reference/android/provider/DocumentsContract.Document
