package com.remory.backend.study;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReviewIntervalsTest {
    private final StudyRepository repository = mock(StudyRepository.class);
    private final StudyService service = new StudyService(repository);

    @Test
    void previewsFourRatingsFromScheduledHistoryWithoutWriting() {
        when(repository.findProgress("owner", "card", false))
                .thenReturn(Optional.of(new StudyData.ReviewProgress("card", Instant.now(), 1)));
        var review = new StudyData.Review("previous", "card", "good", Instant.now().minusSeconds(259200), "scheduled", null);
        when(repository.findRecentScheduledReviews(eq("owner"), eq("card"), any(), isNull(), eq(32)))
                .thenReturn(List.of(), List.of(review));
        assertThat(service.reviewIntervals("owner", "card"))
                .containsEntry("again", 600L).containsEntry("hard", 86400L)
                .containsEntry("good", 259200L).containsEntry("easy", 604800L);
        assertThat(service.reviewIntervals("owner", "card").get("good")).isGreaterThan(259200L);
        verify(repository, never()).insertReview(any(), any());
        verify(repository, never()).updateSchedule(any(), any());
    }

    @Test
    void unknownCardDoesNotExposeHistory() {
        assertThatThrownBy(() -> service.reviewIntervals("other", "card"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404");
        verify(repository, never()).findRecentScheduledReviews(any(), any(), any(), any(), anyInt());
    }
}
