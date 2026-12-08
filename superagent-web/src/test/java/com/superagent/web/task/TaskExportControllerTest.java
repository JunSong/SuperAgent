package com.superagent.web.task;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The export's CSV: values with commas, quotes or newlines are quoted; null is empty. */
class TaskExportControllerTest {

    @Test
    void csvQuotesOnlyWhatNeedsIt() {
        String csv = TaskExportController.csv(List.of(
                new String[]{"a", "b,c", "d\"e", "f\ng"},
                new String[]{"1", null, "3", "4"}));

        assertThat(csv).isEqualTo("a,\"b,c\",\"d\"\"e\",\"f\ng\"\n1,,3,4\n");
    }
}
