package replay

/** Setup's control that opens a file of [kind]: "Add definition" for a definition, "Choose"/"Change" for the BIN. */
internal fun setupOpenTag(kind: String): String = if (kind == "bin") "setup-choose-bin" else "setup-add-definition"

/** Where Setup names the open file of [kind]: the BIN row, or the definition in use. */
internal fun setupFileNameTag(kind: String): String = if (kind == "bin") "setup-active-bin-name" else "setup-active-definition-name"
