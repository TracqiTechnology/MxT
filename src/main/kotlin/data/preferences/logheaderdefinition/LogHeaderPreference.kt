package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract

object LogHeaderPreference {
    private val prefs = LogHeaderNodes.me7

    fun getHeader(header: Me7LogFileContract.Header): String {
        return prefs.get(header.name, header.defaultHeader)
    }

    fun setHeader(header: Me7LogFileContract.Header, value: String) {
        prefs.put(header.name, value)
        header.header = value
    }

    fun loadHeaders() {
        for (header in Me7LogFileContract.Header.entries) {
            header.header = prefs.get(header.name, header.defaultHeader)
        }
    }
}
