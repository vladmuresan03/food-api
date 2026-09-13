package com.foodfinder.personal;

public final class ApiFailures {
    private ApiFailures() {}
    public static PersonalError unavailable(){return new PersonalError(503,"service_unavailable","Serviciul nu răspunde momentan. Încearcă din nou.",null);}
    public static boolean databaseUnavailable(Throwable failure){
        for(Throwable cause=failure;cause!=null;cause=cause.getCause())
            if(cause instanceof org.springframework.dao.DataAccessResourceFailureException
                || cause instanceof org.springframework.dao.TransientDataAccessResourceException
                || cause instanceof org.springframework.transaction.CannotCreateTransactionException
                || cause instanceof java.sql.SQLNonTransientConnectionException
                || cause instanceof java.sql.SQLTransientConnectionException) return true;
        return false;
    }
}
