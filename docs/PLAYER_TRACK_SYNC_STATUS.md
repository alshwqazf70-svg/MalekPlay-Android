# Track synchronization status

Audio and subtitle delay adjustment is planned, not implemented. The current
player UI offers track selection and subtitle appearance, with no enabled delay
controls or success messages claiming synchronization was applied.

`TrackPreferenceEntity.subtitleDelayMs` and `audioDelayMs` are retained unchanged
for Room schema and migration compatibility. Track selection saves preserve any
existing offsets. Restoring a track preference does not interpret these columns
as a playback effect. Database version and exported schemas remain unchanged.

There is no common, safe public offset setter across the current Media3 audio,
native ASS, external subtitle and remote playback paths. Changing stored values
alone would misrepresent playback behavior. A future implementation needs an
actual timestamp-aware renderer/audio path, seek/reset and item-transition
semantics, and tests for external subtitles, ASS, cast routing and A/V sync on
devices before enabling controls. The reserved columns are not a support claim.
