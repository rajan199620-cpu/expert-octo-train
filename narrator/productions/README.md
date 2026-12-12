# Productions

Directed books, saved so the direction survives a fresh checkout. Each folder is a `narrate`
workspace without its audio and cache (those regenerate from the scripts).

To render one, copy it into your books folder and run the usual commands:

```bash
cp -r productions/the-picture-of-dorian-gray books/
narrate cast the-picture-of-dorian-gray -e gemini
narrate render the-picture-of-dorian-gray -e gemini
narrate build the-picture-of-dorian-gray
```

- **the-picture-of-dorian-gray**: Oscar Wilde (1890/1891, public domain). 21 chapters (Preface + 20),
  about 79,000 words and 8.5 hours. Every segment was directed by hand in Claude Code: speaker, delivery and pauses.
  The text was checked word for word against the source.
