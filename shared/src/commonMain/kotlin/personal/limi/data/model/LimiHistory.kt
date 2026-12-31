package personal.limi.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlin.time.Clock
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime

@Entity
data class LimiHistoryEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val originUrl: String,
  val processedUrl: String,
  val datetime: String =
    Clock.System.now().toLocalDateTime(TimeZoneContext.System.currentTimeZone()).toString(),
)
