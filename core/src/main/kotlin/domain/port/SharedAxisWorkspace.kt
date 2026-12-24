package domain.port

import domain.math.map.Map3d
import kotlinx.coroutines.flow.Flow

/**
 * Car-scoped domain port for the axes the timing maps take from KFMIOP, and the LDRPID -> Optimizer transfer.
 */
interface SharedAxisWorkspace {
    val kfmiopEditedYAxis: Flow<Array<Double>?>
    val kfmiopEditedXAxis: Flow<Array<Double>?>

    fun setKfmiopEditedYAxis(axis: Array<Double>?)
    fun setKfmiopEditedXAxis(axis: Array<Double>?)

    /** Stage calculated LDRPID KFLDRL / KFLDIMX maps for one-shot import in the Optimizer. */
    fun exportLdrpidKfldrl(map: Map3d) {}
    fun exportLdrpidKfldimx(map: Map3d) {}
    fun importLdrpidKfldrl(): Map3d? = null
    fun peekLdrpidKfldrl(): Map3d? = null
    fun importLdrpidKfldimx(): Map3d? = null
    fun peekLdrpidKfldimx(): Map3d? = null
    fun clearLdrpidTransfer() {}
}
