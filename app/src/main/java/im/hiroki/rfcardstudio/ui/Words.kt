package im.hiroki.rfcardstudio.ui

import im.hiroki.rfcardstudio.R
import im.hiroki.rfcardstudio.modem.StudioError.Kind
import im.hiroki.rfcardstudio.rfcard.LeftOut

/** The string for each outcome, failure and reason. */

internal fun doneText(what: Notice.What): Int = when (what) {
    Notice.What.MODIFIED -> R.string.done_modified
    Notice.What.STOCK -> R.string.done_stock
    Notice.What.REMOVED -> R.string.done_removed
    Notice.What.RESTARTED -> R.string.done_restart
    Notice.What.SUBBAND_INSTALLED -> R.string.done_subband_installed
    Notice.What.SUBBAND_REMOVED -> R.string.done_subband_removed
    Notice.What.CHANNELS -> R.string.done_channels
}

internal fun failureText(kind: Kind?): Int = when (kind) {
    Kind.NOT_QUALCOMM -> R.string.fail_not_qualcomm
    Kind.NO_SU -> R.string.fail_no_su
    Kind.ROOT_DENIED -> R.string.fail_root_denied
    Kind.NO_MODEM -> R.string.fail_no_modem
    Kind.NO_ANSWER -> R.string.fail_no_answer
    Kind.REFUSED -> R.string.fail_refused
    Kind.NO_CARD -> R.string.fail_no_card
    Kind.NO_CARD_FILES -> R.string.fail_no_card_files
    Kind.CARD_FILE_MISSING -> R.string.fail_card_file_missing
    Kind.WRITE_UNDONE -> R.string.fail_write_undone
    Kind.WRITE_LEFT -> R.string.fail_write_left
    Kind.RESTART_TIMEOUT -> R.string.fail_restart_timeout
    Kind.BACKUP -> R.string.fail_backup
    Kind.SUBBAND -> R.string.fail_subband
    null -> R.string.fail_other
}

/** What to do about it, where there is something. */
internal fun failureHelp(kind: Kind?): Int? = when (kind) {
    Kind.NO_SU, Kind.ROOT_DENIED -> R.string.help_root
    Kind.NO_MODEM -> R.string.help_no_modem
    Kind.NOT_QUALCOMM -> R.string.help_not_qualcomm
    Kind.WRITE_LEFT -> R.string.help_write_left
    Kind.RESTART_TIMEOUT -> R.string.help_restart_timeout
    Kind.BACKUP -> R.string.help_backup
    else -> null
}

internal fun leftOutText(kind: LeftOut): Int = when (kind) {
    LeftOut.NO_PATH -> R.string.left_no_path
    LeftOut.NEVER_PAIRED -> R.string.left_never_paired
    LeftOut.SHARED -> R.string.left_shared
    LeftOut.PATH_SET -> R.string.left_path_set
    LeftOut.NO_ROUTE -> R.string.left_no_route
    LeftOut.NOT_BUILT -> R.string.left_not_built
    LeftOut.THERE_ALREADY -> R.string.left_there_already
    LeftOut.OTHER -> R.string.left_other
}

internal fun stepText(step: Step): Int = when (step) {
    Step.CHECKING -> R.string.step_checking
    Step.BUILDING -> R.string.step_building
    Step.BACKING_UP -> R.string.step_backing_up
    Step.WRITING -> R.string.step_writing
    Step.REMOVING -> R.string.step_removing
    Step.RESTARTING -> R.string.step_restarting
    Step.SAVING -> R.string.step_saving
    Step.PREPARING -> R.string.step_preparing
    Step.INSPECTING -> R.string.step_inspecting
    Step.TESTING -> R.string.step_testing
}
