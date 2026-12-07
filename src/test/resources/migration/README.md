# Migration fixture

`prefs-me7-551m.xml` is a `java.util.prefs` export (`Preferences.userRoot().exportSubtree`) of what MxT
(the preferences classes as of master 7006664) holds after a user has: set the platform to ME7, opened
`example/me7/bin/8D0907551M-0002.bin` with `example/me7/xdf/8D0907551M-20190711.xdf` on the Configuration
screen, and applied the "Audi B5 S4 2.7T" profile. It was produced by running those steps through
`ReplayHarness` and exporting, not written by hand.

The directory of the two files is `@@DIR@@` in the export; `MigrationReplayTest` replaces it with a folder
holding copies of the two files before importing the preferences.
