package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.edi.RetailerProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Where the files are: a folder per retailer in the inbox, the outbox and the archive. */
@Component
class Folders {

  private final Path data;

  Folders(@Value("${edisaga.data-dir}") Path data) throws IOException {
    this.data = data;
    for (RetailerProfile retailer : RetailerProfile.values()) {
      Files.createDirectories(inbox(retailer));
      Files.createDirectories(outbox(retailer.name()));
      Files.createDirectories(again(retailer));
    }
  }

  Path inbox(RetailerProfile retailer) {
    return data.resolve("inbox").resolve(retailer.name());
  }

  Path outbox(String retailer) {
    return data.resolve("outbox").resolve(retailer);
  }

  Path archive(RetailerProfile retailer) {
    return data.resolve("archive").resolve(retailer.name());
  }

  /** For files that we had already taken in. */
  Path again(RetailerProfile retailer) {
    return archive(retailer).resolve("again");
  }
}
