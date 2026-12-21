package com.samsung.android.sdk.routines.v3.internal

// The One UI v3 discovery protocol uses this exact component name. Playback
// logic and caller validation live in the app, without a bundled vendor SDK.
class RoutineSdkContentProvider : app.echobay.music.SamsungRoutineProvider()
