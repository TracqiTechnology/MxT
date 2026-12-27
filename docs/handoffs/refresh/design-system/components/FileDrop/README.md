# FileDrop

Where a file comes in: the stock BIN for a new car, a BIN to import as a revision, logs to attach.

**You provide** the file once dropped (name in mono, size) and what MxT detected from it.

- Empty: a dashed `mxt-drop-edge` zone on `mxt-drop-fill` with `chamfer-drop` corners and one line: "Drop the stock BIN, or choose a file".
- Filled: the file name and size, with "Replace" (small secondary). Under it, a plate with what was detected (ECU family chip, tier tag, profile and definition found) and "Change" as a link.
- Say what MxT does with the file: "MxT copies it in and never changes it."
