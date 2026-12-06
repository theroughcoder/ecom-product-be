package be.ecom_backend.controller;

import be.ecom_backend.dto.request.SearchRequestDto;
import be.ecom_backend.dto.response.ProductResponse;
import be.ecom_backend.dto.response.SearchResponseDto;
import be.ecom_backend.service.SearchService;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/search")
@RequiredArgsConstructor
public class SearchController {

//    private final SearchService searchService;
//
//    @GetMapping
//    public ResponseEntity<SearchResponseDto<ProductResponse>> search(SearchRequestDto request) {
//        return ResponseEntity.ok(searchService.search(request));
//    }
    private final SearchService service;

    // q is free text ("chips under 1000", or "all" for no text).
    // category, price ("min-max" | "all"), rating ("4" | "all"), order, page and size bind into SearchRequestDto.
    @GetMapping("/embedded-search")
    public SearchResponseDto<ProductResponse> search(
            @RequestParam(defaultValue = "all") @Size(max = 200) String q,
            SearchRequestDto filters) {
        return service.search(q, filters);
    }
}

