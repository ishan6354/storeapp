package com.stranger.storagenode;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
		"storeapp.node.shared-token=test-only-storage-node-token"
})
class StorageNodeApplicationTests {

	@Test
	void contextLoads() {
	}

}
