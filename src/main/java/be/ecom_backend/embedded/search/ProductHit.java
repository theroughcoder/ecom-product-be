package be.ecom_backend.embedded.search;

public record ProductHit(long id, String name, String slug, String image, double price, double rating) {}

