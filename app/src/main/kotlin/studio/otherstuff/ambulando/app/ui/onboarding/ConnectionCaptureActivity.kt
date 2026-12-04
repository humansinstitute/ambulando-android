package studio.otherstuff.ambulando.app.ui.onboarding

/** Offline single-shot ZXing capture. CaptureManager releases camera on pause/destroy,
 * stops decoding after the first result and handles denial/cancel without connection side effects. */
class ConnectionCaptureActivity : com.journeyapps.barcodescanner.CaptureActivity()
