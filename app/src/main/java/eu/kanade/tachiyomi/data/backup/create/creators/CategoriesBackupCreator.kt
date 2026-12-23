package eu.kanade.tachiyomi.data.backup.create.creators

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.backupCategoryMapper
import tachiyomi.domain.backup.repository.SyncStateRepository
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category

@Inject
class CategoriesBackupCreator(
    private val getCategories: GetCategories,
    private val syncStateRepository: SyncStateRepository,
) {

    suspend operator fun invoke(): List<BackupCategory> {
        val syncStates = syncStateRepository.getCategories().associateBy { it.id }
        return getCategories.await()
            .filterNot(Category::isSystemCategory)
            .map { category ->
                backupCategoryMapper(category).also {
                    val state = syncStates[category.id] ?: return@also
                    it.uid = state.uid
                    it.version = state.stamp.version
                    it.lastModifiedAt = state.stamp.modifiedAt
                }
            }
    }
}
