package com.superagent.core.project;

/**
 * Makes a project's lead agent: the one agent a project has, which every member talks to and which coordinates the
 * project's work (handing pieces to the member's own agents). Lives with agents; projects only call it.
 */
public interface ProjectLeads {

    /** A new agent owned by the project's owner, briefed as this project's lead; returns its id. */
    String createLead(String owner, String projectName);
}
