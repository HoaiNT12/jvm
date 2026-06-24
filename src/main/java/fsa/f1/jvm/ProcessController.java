package fsa.f1.jvm;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProcessController {

	private static final int ITEM_COUNT = 150_000;
	private static final int ESTIMATED_CHARS_PER_ITEM = 8;

	@GetMapping("/process")
	public String processData() {
		long startTime = System.currentTimeMillis();

		String result = "";
		for (int i = 0; i < ITEM_COUNT; i++) {
			result += " " + i;
		}

		long endTime = System.currentTimeMillis();
		return "Processing finished in " + (endTime - startTime)
				+ " ms. Result length: " + result.length();
	}
}
