cmake_minimum_required(VERSION 3.22.1)
project(aaudioout C)

add_library(aaudioout SHARED aaudio_out.c feedback.c cherryavp/avp_afe_howling.c)
find_library(log-lib log)
target_link_libraries(aaudioout aaudio dl m ${log-lib})
