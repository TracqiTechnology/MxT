package support

/** The tracked ME7 logs used to reproduce #680. */
val publicSteadyDutyMe7Logs = listOf(
    "log_typical_20180722_131032.csv",
    "log_typical_20181230_101420.csv",
    "log_typical_20190105_094614.csv",
    "log_typical_20190120_150427.csv",
    "log_typical_20190623_172212.csv",
    "log_typical_20190714_085416.csv",
    "log_typical_20200825_141742.csv",
    "log_typical_20200829_210803.csv",
    "log_typical_20200906_111205.csv",
    "log_typical_20200922_105012.csv",
    "log_typical_20201016_211141.csv",
    "me7logger.csv",
).map { "example/me7/logs/me7/$it" }
