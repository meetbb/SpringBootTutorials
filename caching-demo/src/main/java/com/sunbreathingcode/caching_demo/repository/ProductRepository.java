package com.sunbreathingcode.caching_demo.repository;

import com.sunbreathingcode.caching_demo.model.Product;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProductRepository extends JpaRepository<Product, Long> {
}
