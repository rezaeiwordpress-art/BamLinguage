package com.example.domain.usecase

import android.content.Context
import android.util.Log
import com.example.content.importer.JsonContentPackageImporter
import com.example.content.importer.PackageImportPreview
import com.example.domain.model.ImportValidationError
import com.example.domain.model.ImportValidationErrorCode
import com.example.domain.model.PackageImportResult
import com.example.domain.repository.ContentRepository
import com.example.domain.repository.PreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class ImportContentPackageUseCase(
  private val importer: JsonContentPackageImporter,
) {
  suspend fun preview(
    rawJson: String,
    allowSameVersionOverwrite: Boolean = false,
  ): PackageImportPreview =
    importer.previewFromJson(
      rawJson = rawJson,
      allowSameVersionOverwrite = allowSameVersionOverwrite,
    )

  suspend operator fun invoke(
    rawJson: String,
    allowSameVersionOverwrite: Boolean = false,
  ): PackageImportResult =
    importer.importFromJson(
      rawJson = rawJson,
      isBundledSample = false,
      allowSameVersionOverwrite = allowSameVersionOverwrite,
    )
}

class EnsureBundledSamplePackageUseCase(
  private val appContext: Context,
  private val contentRepository: ContentRepository,
  private val preferencesRepository: PreferencesRepository,
  private val importer: JsonContentPackageImporter,
) {
  suspend operator fun invoke(forceReload: Boolean = false): PackageImportResult? {
    val prefs = preferencesRepository.userPreferences.first()
    val existingCount = contentRepository.getPackageCount()
    if (!forceReload && (existingCount >= SAMPLE_ASSET_PATHS.size || prefs.sampleSeedAttempted)) {
      return null
    }

    var lastSuccess: PackageImportResult? = null
    var lastFailure: PackageImportResult.Failure? = null
    var successCount = 0

    for (assetPath in SAMPLE_ASSET_PATHS) {
      try {
        val rawJson = appContext.assets.open(assetPath).bufferedReader().use { it.readText() }
        when (
          val result =
            importer.importFromJson(
              rawJson = rawJson,
              isBundledSample = true,
              allowSameVersionOverwrite = true,
            )
        ) {
          is PackageImportResult.Success -> {
            successCount++
            lastSuccess = result
            preferencesRepository.setSelectedPackageId(result.packageId)
          }
          is PackageImportResult.Failure -> {
            Log.e(
              TAG,
              "Bundled sample import failed for $assetPath: ${result.errors.joinToString { it.messageEn }}",
            )
            lastFailure = result
          }
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        Log.e(TAG, "Unexpected failure reading/importing bundled sample $assetPath", t)
        lastFailure =
          PackageImportResult.Failure(
            listOf(
              ImportValidationError(
                code = ImportValidationErrorCode.DATABASE_FAILURE,
                fieldPath = assetPath,
                messageFa = "خطا در بارگذاری بسته نمونه: ${t.message ?: ""}",
                messageEn = "Bundled sample load failed for $assetPath: ${t.message ?: "unknown"}",
              )
            )
          )
      }
    }

    if (successCount == SAMPLE_ASSET_PATHS.size) {
      preferencesRepository.markSampleSeedAttempted(true)
    }
    return lastSuccess ?: lastFailure
  }

  companion object {
    private const val TAG = "EnsureBundledSample"
    const val SAMPLE_ASSET_PATH = "sample_packages/bamiyan_morning_dialogue.json"
    const val STORY_SAMPLE_ASSET_PATH = "sample_packages/a_late_train_story.json"
    val SAMPLE_ASSET_PATHS = listOf(SAMPLE_ASSET_PATH, STORY_SAMPLE_ASSET_PATH)
  }
}
