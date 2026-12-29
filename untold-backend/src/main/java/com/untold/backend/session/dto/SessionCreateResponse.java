package com.untold.backend.session.dto;

import java.util.UUID;

import lombok.Getter;

@Getter
public class SessionCreateResponse {
	private final UUID id;

	public SessionCreateResponse(UUID id) {
		this.id = id;
	}
}
