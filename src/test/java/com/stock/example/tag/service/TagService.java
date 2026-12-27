package com.stock.example.tag.service;

import com.stock.example.tag.dto.request.TagCreateRequest;
import com.stock.example.tag.dto.response.TagResponse;
import com.stock.example.tag.entity.Tag;
import com.stock.example.tag.repository.TagRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TagService {
    private final TagRepository tags;

    public TagService(TagRepository tags) {
        this.tags = tags;
    }

    @Transactional
    public TagResponse create(TagCreateRequest request) {
        Tag saved = tags.save(new Tag(request.name().strip()));
        return TagResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public TagResponse find(Long id) {
        return tags.findById(id)
                .map(TagResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
