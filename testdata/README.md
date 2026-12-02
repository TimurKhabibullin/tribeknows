# Test data

| Path | What it is |
|---|---|
| `formats/` | One sample per supported document format (PDF, DOCX, HTML, MHTML, Safari webarchive, Markdown, TXT) for parser tests |
| `eval/docs/` | Reference documents for the retrieval bench, in Russian and English on purpose: the bench checks cross-language search |
| `eval/questions.tsv`, `eval/out-of-base.txt` | Questions with the expected file and key phrase, and questions the knowledge base cannot answer |
| `eval/code-questions.tsv`, `eval/petclinic-questions.tsv` | Code search questions for the TribeKnows repository and for Spring PetClinic |
| `eval/petclinic-gen-classes.txt` | Ten PetClinic classes without tests, used to measure generated tests |
| `code/` | Small Spring services (`shop-orders`, `shop-billing`) and samples for code index and generation tests |
| `external/` | Not in git. `./fetch-external.sh` clones Spring PetClinic Microservices at a pinned commit |
