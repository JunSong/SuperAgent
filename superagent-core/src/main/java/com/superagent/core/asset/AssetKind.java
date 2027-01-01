package com.superagent.core.asset;

/** What an asset row points at. New kinds add an enum constant and a source adapter; the table stays the same. */
public enum AssetKind {
    FILE,
    AGENT,
    MEMORY,
    SKILL,
    WORK_TYPE,
    PROJECT,
    GLOSSARY,
    KNOWLEDGE_BASE
}
