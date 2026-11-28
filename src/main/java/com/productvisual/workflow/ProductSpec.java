package com.productvisual.workflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;

public record ProductSpec(@NotBlank @Size(max=40) String category, @NotBlank @Size(max=80) String subcategory,
        @NotBlank @Size(max=60) String name, @Min(1) @Max(1000) int itemCount,
        @NotBlank @Size(max=2000) String description,
        @NotEmpty @Size(max=20) List<@NotBlank @Size(max=300) String> materials,
        @NotEmpty @Size(max=20) List<@NotBlank @Size(max=500) String> details,
        @NotEmpty @Size(max=20) List<@NotBlank @Size(max=500) String> preserve,
        @NotNull @Size(max=20) List<@NotBlank @Size(max=300) String> excludedContext,
        @NotNull @Size(max=20) List<@NotBlank @Size(max=300) String> visibilityLimits,
        @NotNull @Size(min=5,max=5) List<@Valid Copy> copy) {
    public record Copy(@NotBlank @Size(max=16) String title, @NotBlank @Size(max=49) String body) { }
}
