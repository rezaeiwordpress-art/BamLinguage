package com.example.app

import android.app.Application
import android.util.Log
import com.example.domain.model.PackageImportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BamLinguageApplication : Application() {
  lateinit var container: AppContainer
    private set

  private val applicationScope = CoroutineScope(SupervisorJob())

  override fun onCreate() {
    super.onCreate()
    container = DefaultAppContainer(this)
    applicationScope.launch(container.dispatchers.io) {
      try {
        val result = container.ensureBundledSamplePackageUseCase(forceReload = false)
        if (result is PackageImportResult.Failure) {
          Log.e(
            TAG,
            "Bundled sample seeding failed: ${result.errors.joinToString { it.messageEn }}",
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        Log.e(TAG, "Unexpected error while seeding bundled samples", t)
      }
    }
  }

  companion object {
    private const val TAG = "BamLinguageApp"
  }
}
