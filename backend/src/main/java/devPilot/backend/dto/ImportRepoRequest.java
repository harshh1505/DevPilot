package devPilot.backend.dto;

import jakarta.validation.constraints.NotBlank;

public record ImportRepoRequest(
        @NotBlank String url) {
}
