package studio.otherstuff.ambulando.app

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

/** Decoded images are read, returned and kept only while the image may be read, inside their own cache instance and epoch. */
@RunWith(RobolectricTestRunner::class)
class StoredBitmapCacheTest {
    private val owner = Any()
    private val key = StoredBitmapCache.Key(owner, "workspace", "object", 2048)

    private fun image(): ImageBitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()

    @After fun tearDown() = StoredBitmapCache.clear()

    @Test fun aWarmImageIsReusedWithoutDecodingAgain() = runBlocking {
        val decodes = AtomicInteger()
        val first = StoredBitmapCache.load(key, { true }) { decodes.incrementAndGet(); image() }
        val second = StoredBitmapCache.load(key, { true }) { decodes.incrementAndGet(); image() }
        assertSame(first, second)
        assert(decodes.get() == 1)
    }

    @Test fun aWarmImageIsNotReturnedOnceReadIsDenied() = runBlocking {
        StoredBitmapCache.load(key, { true }) { image() }
        val decodes = AtomicInteger()
        assertNull(StoredBitmapCache.load(key, { false }) { decodes.incrementAndGet(); image() })
        assert(decodes.get() == 0) { "nothing is read while denied" }
    }

    @Test fun revocationDuringTheDecodeReturnsAndKeepsNothing() = runBlocking {
        var readable = true
        val result = StoredBitmapCache.load(key, { readable }) { readable = false; image() }
        assertNull(result)
        assertNull(StoredBitmapCache.get(key))
    }

    @Test fun lockOrSwitchDuringTheDecodeReturnsAndKeepsNothing() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val loading = async { StoredBitmapCache.load(key, { true }) { entered.complete(Unit); release.await(); image() } }
        entered.await()
        StoredBitmapCache.clear()
        release.complete(Unit)
        assertNull(loading.await())
        assertNull(StoredBitmapCache.get(key))
    }

    @Test fun anotherCacheInstanceNeverMatches() = runBlocking {
        StoredBitmapCache.load(key, { true }) { image() }
        assertNull(StoredBitmapCache.get(StoredBitmapCache.Key(Any(), "workspace", "object", 2048)))
        assertNull(StoredBitmapCache.get(StoredBitmapCache.Key(owner, "other-workspace", "object", 2048)))
    }
}
