package com.uber.common.db;

import com.uber.common.db.ReadReplica.Progress;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Up to which moment the copy has everything, from positions in the database's log. */
class ReadReplicaProgressTest {

    private final Progress progress = new Progress();

    @Test
    void theCopyHasEverythingFromBeforeTheLastPositionItHasReached() {
        progress.mainHasWritten(1_000, 50);
        progress.mainHasWritten(2_000, 70);
        progress.mainHasWritten(3_000, 90);
        assertThat(progress.copyHasRead(40)).isEqualTo(Progress.SAME_AS_BEFORE);
        assertThat(progress.copyHasRead(75)).isEqualTo(2_000);
        assertThat(progress.copyHasRead(75)).as("nothing new").isEqualTo(Progress.SAME_AS_BEFORE);
        assertThat(progress.copyHasRead(90)).isEqualTo(3_000);
    }

    /** After a crash it can open before the point it had reached, and must not be trusted with what it had. */
    @Test
    void aCopyThatWentBackIsNotTrustedUntilItHasCaughtUp() {
        progress.mainHasWritten(1_000, 50);
        assertThat(progress.copyHasRead(60)).isEqualTo(1_000);
        progress.mainHasWritten(2_000, 80);
        assertThat(progress.copyHasRead(30)).isEqualTo(Progress.UNKNOWN);
        assertThat(progress.copyHasRead(40)).as("on its way, still too old").isEqualTo(Progress.SAME_AS_BEFORE);
        assertThat(progress.copyHasRead(80)).isEqualTo(2_000);
    }

    @Test
    void aCopyThatHasBeenAwayForLongCatchesUpAgain() {
        for (int i = 1; i <= 500; i++) {
            progress.mainHasWritten(i * 1_000L, i);
        }
        assertThat(progress.copyHasRead(300)).as("this long ago is not remembered").isEqualTo(Progress.SAME_AS_BEFORE);
        assertThat(progress.copyHasRead(500)).isEqualTo(500_000);
    }
}
