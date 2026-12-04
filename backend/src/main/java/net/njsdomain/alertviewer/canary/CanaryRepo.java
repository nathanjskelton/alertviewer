package net.njsdomain.alertviewer.canary;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CanaryRepo extends MongoRepository<CanaryEntry, String> {

    List<CanaryEntry> findByAlertmanager(String alertmanager);
}
